/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.config.ArgosProperties;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.items.HealthItem;
import io.argos.server.ndm.items.IfStateItem;
import io.argos.server.ndm.items.InterfacesItem;
import io.argos.server.ndm.items.InventoryItem;
import io.argos.server.ndm.items.Mib;
import io.argos.server.ndm.items.ReachabilityItem;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import javax.management.ObjectName;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * Resource limits of the polling runner (docs/24 sections 2.3, 5.3 and 5.7; T-SV-304): the worker
 * pool and its queue, the memory a device costs and the varbind cap of one poll. The devices are
 * fake (an in-memory session behind the fake transport); nothing goes on the network.
 */
@Tag("req:C-307")
class SnmpRunnerResourceTest {

  /** Interfaces of the memory test's devices (the docs/24 section 5.7 reference). */
  private static final int PORTS = 100;

  /** Devices of the memory test: the heap growth is divided by this. */
  private static final int DEVICES = 50;

  /** The memory budget of a device with {@link #PORTS} interfaces (docs/24 section 5.7). */
  private static final long DEVICE_BUDGET_BYTES = 64 * 1024;

  // --- T-SV-304a workers and queue ---

  @Test
  @DisplayName(
      "T-SV-304a argos.ndm.workers is 32 by default and 1 to 128: the configuration check refuses 0"
          + " and 129 and the runner clamps any other value it is given")
  void workers() {
    ArgosProperties defaults =
        new Binder(new MapConfigurationPropertySource(Map.of()))
            .bindOrCreate("argos", ArgosProperties.class);
    assertThat(defaults.ndm().workers()).isEqualTo(32);
    try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
      Validator validator = factory.getValidator();
      for (String ok : List.of("1", "32", "128")) {
        assertThat(ndmViolations(validator, ok)).as(ok).isEmpty();
      }
      for (String bad : List.of("0", "129")) {
        assertThat(ndmViolations(validator, bad)).as(bad).containsExactly("ndm.workers");
      }
    }
    for (int[] c : new int[][] {{32, 32}, {128, 128}, {129, 128}, {500, 128}, {1, 1}, {0, 1}}) {
      RunnerRig rig = new RunnerRig(1, c[0], false, (r, i) -> List.of(new ReachabilityItem()));
      assertThat(rig.runner.workerCount()).as("configured %d", c[0]).isEqualTo(c[1]);
    }
  }

  private static Set<String> ndmViolations(Validator validator, String workers) {
    ArgosProperties p =
        new Binder(new MapConfigurationPropertySource(Map.of("argos.ndm.workers", workers)))
            .bindOrCreate("argos", ArgosProperties.class);
    return validator.validate(p).stream()
        .map(v -> v.getPropertyPath().toString())
        .filter(path -> path.startsWith("ndm."))
        .collect(Collectors.toSet());
  }

  @Test
  @DisplayName(
      "T-SV-304a the work queue holds at most one run per device: a device queued or running is"
          + " not queued again by later scheduling passes, a finished device is queued again when"
          + " due, and a refused hand-off leaves the device free for the next pass")
  void queue() {
    List<Runnable> queued = new ArrayList<>();
    RunnerRig rig = new RunnerRig(10, 4, false, (r, i) -> List.of(new ReachabilityItem()));
    rig.load(
        new TreeMap<>(
            Map.of(
                Mib.SYS_UPTIME,
                SnmpValue.timeTicks(1_000),
                Mib.SYS_OBJECT_ID,
                SnmpValue.oid(Oid.parse("1.3.6.1.4.1.9.1.9001")))));
    rig.runner.startManual(queued::add);
    rig.runner.tick();
    assertThat(queued).hasSize(10);
    for (int s = 0; s < 120; s++) { // two minutes of passes while nothing runs
      rig.clock.advance(Duration.ofSeconds(1));
      rig.runner.tick();
    }
    assertThat(queued).hasSize(10);

    List<Runnable> first = List.copyOf(queued);
    queued.clear();
    first.forEach(Runnable::run);
    assertThat(rig.runner.busyWorkers()).isZero();
    rig.clock.advance(Duration.ofSeconds(15));
    rig.runner.tick();
    assertThat(queued).hasSize(10);
    List<Runnable> second = List.copyOf(queued);
    queued.clear();
    second.forEach(Runnable::run);

    AtomicInteger refused = new AtomicInteger();
    Executor full =
        task -> {
          refused.incrementAndGet();
          throw new RejectedExecutionException("full");
        };
    rig.runner.startManual(full);
    rig.clock.advance(Duration.ofSeconds(15));
    rig.runner.tick();
    assertThat(refused).hasValue(10);
    rig.runner.startManual(queued::add);
    rig.runner.tick();
    assertThat(queued).as("not stuck as busy after the refusal").hasSize(10);
  }

  // --- T-SV-304b memory per device ---

  @Test
  @DisplayName(
      "T-SV-304b a device with 100 interfaces costs the runner at most 64 KiB after inventory,"
          + " interface, interface-state and health runs (state, counter baselines, rates, profile"
          + " memory, item results): growth of the class histogram after a full GC over 50 devices,"
          + " printed as [t-sv-304b]")
  void memoryPerDevice() throws Exception {
    List<SortedMap<Oid, SnmpValue>> steps = new ArrayList<>();
    for (int step = 0; step < 4; step++) {
      steps.add(RunnerRig.ports(PORTS, step));
    }
    drive(rig(2, steps), steps); // loads every class and code path before the first histogram
    // The fake device's values (one map for all devices) and the stubs exist before the baseline;
    // what the fake transport records about requests is dropped before the second histogram.
    RunnerRig rig = rig(DEVICES, steps);
    // The baseline goes to a file: its parsed class table (thousands of names and counts) would
    // otherwise still be on the heap at the second histogram and count as the runner's growth.
    Path baseline = Files.createTempFile("t-sv-304b-", ".txt");
    long before = Histogram.save(baseline);
    drive(rig, steps);
    rig.transport.policies.clear();
    rig.transport.tablesRead.clear();
    rig.transport.opened.clear();
    // A stub keeps the arguments of its last call (the last device's full inventory rows).
    org.mockito.Mockito.clearInvocations(rig.repo, rig.inventory);
    Histogram after = Histogram.take();
    Histogram start = Histogram.parse(Files.readString(baseline));
    Files.delete(baseline);

    for (NdmDevice d : rig.devices) {
      DeviceState state = rig.runner.memory(d.id());
      assertThat(state).isNotNull();
      assertThat(state.interfaces()).hasSize(PORTS);
      assertThat(state.interfaces())
          .allSatisfy(
              i -> {
                assertThat(i.record.monitored()).isTrue();
                assertThat(i.lastRates).as("rates after two interface runs").isNotNull();
                assertThat(i.record.ifAlias()).as("ifAlias stays in PostgreSQL").isNull();
                assertThat(i.record.mac()).as("the MAC address stays in PostgreSQL").isNull();
                assertThat(i.record.ifName()).isNotNull();
              });
      assertThat(state.profile.size()).as("profile baselines").isPositive();
      for (String item : List.of(InterfacesItem.ID, IfStateItem.ID, HealthItem.ID)) {
        ItemHealth h = rig.health(d.id(), item);
        assertThat(h.lastSuccessAt()).as(item).isNotNull();
        assertThat(h.status()).as(item).isNotEqualTo(ItemStatus.CRITICAL);
      }
    }
    assertThat(after.instances(DeviceState.Interface.class.getName()))
        .as("the histogram saw the interfaces")
        .isGreaterThanOrEqualTo((long) DEVICES * PORTS);
    // Filler arrays are the JVM's padding of unused heap space, not objects: left out.
    long filler = after.bytesOf(FILLER) - start.bytesOf(FILLER);
    long perDevice = Math.max(0, after.total() - before - filler) / DEVICES;
    System.out.printf(
        Locale.ROOT,
        "[t-sv-304b] %d devices x %d interfaces: %d bytes per device (budget %d; same-JVM"
            + " histogram, heap filler %d bytes left out, reference value)%n",
        DEVICES,
        PORTS,
        perDevice,
        DEVICE_BUDGET_BYTES,
        filler);
    System.out.println("[t-sv-304b] growth " + after.growth(start, 25));
    assertThat(perDevice).isLessThanOrEqualTo(DEVICE_BUDGET_BYTES);
  }

  /** {@code count} devices answering {@code steps}' first values, not started. */
  private static RunnerRig rig(int count, List<SortedMap<Oid, SnmpValue>> steps) {
    RunnerRig rig = new RunnerRig(count, 4, false, RunnerRig::pollingItems);
    rig.load(steps.get(0));
    return rig;
  }

  /** Runs {@code rig} for four minutes over {@code steps} (one minute each). */
  private static RunnerRig drive(RunnerRig rig, List<SortedMap<Oid, SnmpValue>> steps) {
    rig.runner.startManual(Runnable::run);
    rig.load(steps.get(0));
    rig.runner.tick();
    rig.run(60);
    for (int i = 1; i < steps.size(); i++) {
      rig.load(steps.get(i));
      rig.run(60);
    }
    return rig;
  }

  /** The histogram name of the JVM's filler objects. */
  private static final String FILLER = "Ljdk.internal.vm.FillerArray;";

  /** One {@code GC.class_histogram} of this JVM (a full GC first). */
  private record Histogram(long total, Map<String, Long> instances, Map<String, Long> bytes) {

    static Histogram take() throws Exception {
      return parse(text());
    }

    /**
     * Writes a histogram to {@code file} and returns its total; nothing of it stays on the heap.
     */
    static long save(Path file) throws Exception {
      String text = text();
      Files.writeString(file, text);
      return parse(text).total();
    }

    private static String text() throws Exception {
      return (String)
          ManagementFactory.getPlatformMBeanServer()
              .invoke(
                  new ObjectName("com.sun.management:type=DiagnosticCommand"),
                  "gcClassHistogram",
                  new Object[] {new String[0]},
                  new String[] {String[].class.getName()});
    }

    static Histogram parse(String text) {
      long total = -1;
      Map<String, Long> instances = new HashMap<>();
      Map<String, Long> bytes = new HashMap<>();
      for (String line : text.split("\n", -1)) {
        String[] parts = line.trim().split("\\s+", -1);
        if (parts.length >= 3 && parts[0].equals("Total")) {
          total = Long.parseLong(parts[2]);
        } else if (parts.length >= 4 && parts[0].endsWith(":")) {
          instances.merge(parts[3], Long.parseLong(parts[1]), Long::sum);
          bytes.merge(parts[3], Long.parseLong(parts[2]), Long::sum);
        }
      }
      assertThat(total).as("histogram total").isPositive();
      return new Histogram(total, instances, bytes);
    }

    long bytesOf(String className) {
      return bytes.getOrDefault(className, 0L);
    }

    long instances(String className) {
      return instances.getOrDefault(className, 0L);
    }

    /** The {@code n} classes that grew most since {@code before}, as "class +bytes (+count)". */
    String growth(Histogram before, int n) {
      return bytes.entrySet().stream()
          .map(e -> Map.entry(e.getKey(), e.getValue() - before.bytes.getOrDefault(e.getKey(), 0L)))
          .filter(e -> e.getValue() > 0)
          .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
          .limit(n)
          .map(
              e ->
                  e.getKey()
                      + " +"
                      + e.getValue()
                      + " (+"
                      + (instances(e.getKey()) - before.instances(e.getKey()))
                      + ")")
          .collect(java.util.stream.Collectors.joining("; "));
    }
  }

  // --- T-SV-304c varbind cap of one poll ---

  /** An item that records the varbind cap of the session it was given. */
  private static final class CapItem implements SnmpItem {
    final String id;
    final int cap;
    final List<Integer> seen = new ArrayList<>();
    SnmpRunnerTest.FakeTransport transport;

    CapItem(String id, int cap) {
      this.id = id;
      this.cap = cap;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public Duration defaultInterval() {
      return Duration.ofSeconds(60);
    }

    @Override
    public Duration minimumInterval() {
      return Duration.ofSeconds(15);
    }

    @Override
    public int varBindCap() {
      return cap;
    }

    @Override
    public ItemResult collect(SnmpContext context) {
      // The runner opens the item's session right before it calls the item.
      seen.add(transport.policies.get(transport.policies.size() - 1).varBindCap());
      return ItemResult.ok(Map.of());
    }
  }

  @Test
  @DisplayName(
      "T-SV-304c one poll may read 10,000 varbinds and the interface items 50,000 (the hard cap):"
          + " the runner opens each item's session with the item's cap, reachability with 100")
  void varBindCaps() {
    NdmInventoryRepository inventory = RunnerRig.stub(NdmInventoryRepository.class);
    assertThat(new HealthItem().varBindCap()).isEqualTo(SnmpSession.DEFAULT_VARBIND_CAP);
    assertThat(new InterfacesItem(new LongAdder(), new LongAdder()).varBindCap())
        .isEqualTo(SnmpSession.HARD_VARBIND_CAP);
    assertThat(new IfStateItem(inventory).varBindCap()).isEqualTo(SnmpSession.HARD_VARBIND_CAP);
    SnmpItem inventoryItem =
        RunnerRig.pollingItems(RunnerRig.stub(NdmDeviceRepository.class), inventory).get(4);
    assertThat(inventoryItem).isInstanceOf(InventoryItem.class);
    assertThat(inventoryItem.varBindCap()).isEqualTo(SnmpSession.HARD_VARBIND_CAP);

    CapItem standard = new CapItem("cap_default", SnmpSession.DEFAULT_VARBIND_CAP);
    CapItem large = new CapItem("cap_hard", SnmpSession.HARD_VARBIND_CAP);
    RunnerRig rig =
        new RunnerRig(1, 1, false, (r, i) -> List.of(new ReachabilityItem(), standard, large));
    standard.transport = rig.transport;
    large.transport = rig.transport;
    rig.runner.startManual(Runnable::run);
    rig.runner.tick();
    rig.run(30);
    assertThat(standard.seen).containsOnly(10_000).isNotEmpty();
    assertThat(large.seen).containsOnly(50_000).isNotEmpty();
    assertThat(rig.transport.policies)
        .extracting(p -> p.varBindCap())
        .contains(100)
        .containsOnly(100, 10_000, 50_000);
  }

  /** Interfaces of the cut-table device: 5,001 x 10 columns is more than 50,000 varbinds. */
  private static final int LARGE_PORTS = 5_001;

  /** Link-aggregation interfaces (critical) above the monitoring cap's first 1,024 indexes. */
  private static final int LAG_FROM = 4_001;

  private static final int LAGS = 10;

  /** A device with {@link #LARGE_PORTS} up interfaces, a chassis and one IPv4 address. */
  private static SortedMap<Oid, SnmpValue> largeDevice() {
    return largeDevice(LARGE_PORTS);
  }

  /** A switch of {@code ports} interfaces (LAGs from {@link #LAG_FROM} when it has them). */
  private static SortedMap<Oid, SnmpValue> largeDevice(int ports) {
    SortedMap<Oid, SnmpValue> out = new TreeMap<>();
    out.put(Mib.SYS_DESCR, SnmpValue.text("Cisco IOS XE Software, Version 17.09.04a"));
    out.put(Mib.SYS_OBJECT_ID, SnmpValue.oid(Oid.parse("1.3.6.1.4.1.9.1.9001")));
    out.put(Mib.SYS_UPTIME, SnmpValue.timeTicks(5_000_000));
    out.put(Mib.SYS_NAME, SnmpValue.text("core-01.example.net"));
    out.put(Mib.IF_NUMBER, SnmpValue.integer(ports));
    for (int n = 1; n <= ports; n++) {
      boolean lag = n >= LAG_FROM && n < LAG_FROM + LAGS;
      String name = (lag ? "Port-channel" : "TenGigabitEthernet1/") + n;
      out.put(Mib.IF_DESCR.append(n), SnmpValue.text(name));
      out.put(Mib.IF_TYPE.append(n), SnmpValue.integer(lag ? 161 : 6));
      out.put(Mib.IF_SPEED.append(n), SnmpValue.gauge32(4_294_967_295L));
      out.put(
          Mib.IF_PHYS_ADDRESS.append(n),
          SnmpValue.octets(new byte[] {0x02, 0x00, 0x5e, 0x20, (byte) (n >> 8), (byte) n}));
      out.put(Mib.IF_ADMIN_STATUS.append(n), SnmpValue.integer(1));
      out.put(Mib.IF_OPER_STATUS.append(n), SnmpValue.integer(1));
      out.put(Mib.IF_LAST_CHANGE.append(n), SnmpValue.timeTicks(100));
      out.put(Mib.IF_NAME.append(n), SnmpValue.text(name));
      out.put(Mib.IF_HC_IN_OCTETS.append(n), SnmpValue.counter64(1_000L * n));
      out.put(Mib.IF_HIGH_SPEED.append(n), SnmpValue.gauge32(10_000));
      out.put(Mib.IF_ALIAS.append(n), SnmpValue.text("server " + n));
    }
    out.put(Mib.ENT_DESCR.append(1), SnmpValue.text("Chassis"));
    out.put(Mib.ENT_CLASS.append(1), SnmpValue.integer(3));
    out.put(Mib.ENT_MODEL.append(1), SnmpValue.text("C9600"));
    out.put(Mib.ENT_SERIAL.append(1), SnmpValue.text("FXS0000X0X0"));
    out.put(Mib.IP_AD_ENT_IF_INDEX.append(192, 0, 2, 1), SnmpValue.integer(1));
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-304c an interface table past the 50,000-varbind cap of one inventory poll is cut:"
          + " WARNING poll_varbind_cap, the 64-bit probe still answers, 1,024 interfaces are"
          + " monitored with the critical ones first, and a later cut poll keeps the stored"
          + " interfaces, addresses and hardware instead of removing those it did not read")
  void inventoryCut() {
    RunnerRig rig =
        new RunnerRig(
            1,
            1,
            true,
            (repo, inventory) -> {
              List<SnmpItem> all = RunnerRig.pollingItems(repo, inventory);
              return List.of(all.get(0), all.get(4)); // reachability and inventory
            });
    rig.transport.enforceCap = true;
    rig.load(largeDevice());
    rig.runner.startManual(Runnable::run);
    UUID id = rig.devices.get(0).id();
    rig.runner.tick();

    ItemHealth first = rig.health(id, InventoryItem.ID);
    assertThat(first.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(first.reason()).isEqualTo("poll_varbind_cap");
    assertThat(first.facts())
        .containsEntry("interfaces", Integer.toString(LARGE_PORTS))
        .containsEntry("monitored_interfaces", "1024")
        .containsEntry("counter_bits", "64")
        .containsEntry("interfaces_kept", "false")
        .containsEntry("addresses_kept", "true")
        .containsEntry("hardware_kept", "true");
    assertThat(rig.transport.policies)
        .extracting(p -> p.varBindCap())
        .contains(SnmpSession.HARD_VARBIND_CAP);
    List<InterfaceRecord> stored = rig.stored.get(id);
    assertThat(stored).hasSize(LARGE_PORTS);
    Map<Long, Boolean> monitored = new HashMap<>();
    stored.forEach(r -> monitored.put(r.ifIndex(), r.monitored()));
    for (int n = LAG_FROM; n < LAG_FROM + LAGS; n++) {
      assertThat(monitored.get((long) n)).as("critical LAG %d", n).isTrue();
    }
    assertThat(monitored.get(1L)).isTrue();
    assertThat(monitored.get(1024L - LAGS)).isTrue();
    assertThat(monitored.get(1025L - LAGS)).as("past the cap").isFalse();
    assertThat(stored.stream().filter(InterfaceRecord::monitored).count()).isEqualTo(1024);
    assertThat(rig.interfaceWrites).hasValue(1);
    assertThat(rig.addressWrites).as("addresses not read: kept").hasValue(0);
    assertThat(rig.hardwareWrites).as("hardware not read: kept").hasValue(0);

    rig.runner.requestInventory(id, SnmpPollTrigger.Cause.POLL_CHANGE); // the next one, still cut
    rig.run(5);
    ItemHealth second = rig.health(id, InventoryItem.ID);
    assertThat(second.lastRunAt()).isAfter(first.lastRunAt());
    assertThat(second.reason()).isEqualTo("poll_varbind_cap");
    assertThat(second.facts()).containsEntry("interfaces_kept", "true");
    assertThat(rig.interfaceWrites).as("the stored interfaces are not replaced").hasValue(1);
    assertThat(rig.stored.get(id)).isSameAs(stored);
    assertThat(rig.events).noneMatch(e -> e.type() == NdmEvent.Type.INVENTORY_CHANGED);
    assertThat(rig.runner.memory(id).interfaces()).hasSize(LARGE_PORTS);

    // Ten columns of 5,001 interfaces never fit 50,000 varbinds; once the device has 1,000
    // interfaces everything is read and stored again.
    rig.transport.data.clear();
    rig.load(largeDevice(1_000));
    rig.runner.requestInventory(id, SnmpPollTrigger.Cause.POLL_CHANGE);
    rig.run(5);
    ItemHealth whole = rig.health(id, InventoryItem.ID);
    assertThat(whole.lastRunAt()).isAfter(second.lastRunAt());
    assertThat(whole.reason()).isNotEqualTo("poll_varbind_cap");
    assertThat(rig.stored.get(id)).hasSize(1_000);
    assertThat(rig.interfaceWrites).hasValue(2);
    assertThat(rig.addressWrites).hasValue(1);
    assertThat(rig.hardwareWrites).hasValue(1);
  }
}
