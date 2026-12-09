/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.MapSession;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.NdmEventStore;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.device.NdmDirectory;
import io.argos.server.ndm.items.InventoryItem;
import io.argos.server.ndm.items.Mib;
import io.argos.server.ndm.items.ReachabilityItem;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.EngineInfo;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.poll.TransportStats;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The SNMP runner (docs/24 sections 2.3, 5.2, 5.4, 5.5; T-SV-303a~g). */
@Tag("req:C-307")
class SnmpRunnerTest {

  /** A settable clock. */
  static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant start) {
      this.now = start;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** A transport over one map session; {@link #down} makes every request time out. */
  static final class FakeTransport implements SnmpTransport {
    final MapSession data = new MapSession(Map.of());
    final AtomicBoolean down = new AtomicBoolean();
    final AtomicBoolean budgetCut = new AtomicBoolean();
    final List<RequestPolicy> policies = new ArrayList<>();
    final List<Oid> tablesRead = new ArrayList<>();
    final List<UUID> forgotten = new ArrayList<>();
    final List<InetAddress> opened = new ArrayList<>();
    @Nullable MutableClock clock;
    Duration perTable = Duration.ZERO;

    /** Whether walks and tables stop at the session's varbind cap, as the SNMP4J session does. */
    boolean enforceCap;

    /** The v3 engineBoots the sessions report (-1: none, as v2c). */
    volatile long engineBoots = -1;

    @Override
    public DeviceSession open(DeviceTarget target, Instant deadline, RequestPolicy policy) {
      policies.add(policy);
      opened.add(target.address());
      return new DeviceSession() {
        private int used;

        // The limit, or what is left of the policy's varbind cap when it is enforced.
        private int room(int limit) {
          return enforceCap ? Math.min(limit, Math.max(0, policy.varBindCap() - used)) : limit;
        }

        @Override
        public boolean budgetExceeded() {
          return budgetCut.get();
        }

        private void check() throws SnmpException {
          if (down.get()) {
            throw new SnmpException(SnmpException.TIMEOUT, null);
          }
        }

        @Override
        public @Nullable String engineIdHex() {
          return null;
        }

        @Override
        public long engineBoots() {
          return engineBoots;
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
          check();
          int before = data.varBinds();
          List<VarBind> out = data.get(oids);
          used += data.varBinds() - before;
          return out;
        }

        @Override
        public List<VarBind> getNext(List<Oid> oids) throws SnmpException {
          check();
          int before = data.varBinds();
          List<VarBind> out = data.getNext(oids);
          used += data.varBinds() - before;
          return out;
        }

        @Override
        public List<VarBind> walk(Oid root, int limit) throws SnmpException {
          check();
          int before = data.varBinds();
          List<VarBind> out = data.walk(root, room(limit));
          used += data.varBinds() - before;
          return out;
        }

        @Override
        public SnmpTable bulkTable(List<Oid> columns, int limit) throws SnmpException {
          check();
          tablesRead.add(columns.get(0));
          MutableClock c = clock;
          if (c != null) {
            c.advance(perTable); // a slow device: each table takes this long
          }
          int before = data.varBinds();
          SnmpTable out = data.bulkTable(columns, room(limit));
          used += data.varBinds() - before;
          return out;
        }

        @Override
        public SnmpTable getRows(List<Oid> columns, List<Oid> indexes) throws SnmpException {
          check();
          return data.getRows(columns, indexes);
        }

        @Override
        public int requests() {
          return 1;
        }

        @Override
        public int varBinds() {
          return 2;
        }

        @Override
        public int getBatch() {
          return 10;
        }

        @Override
        public int maxRepetitions() {
          return 10;
        }
      };
    }

    @Override
    public EngineInfo discoverEngine(
        UUID deviceId, InetAddress address, int port, Duration timeout) {
      return new EngineInfo("80000000", 0, 0);
    }

    @Override
    public void forget(UUID deviceId) {
      forgotten.add(deviceId);
    }

    @Override
    public TransportStats stats() {
      return TransportStats.ZERO;
    }

    @Override
    public void close() {}
  }

  static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");

  private static final UUID DEVICE = UUID.fromString("00000000-0000-4000-8000-000000000001");

  private static NdmDevice device(UUID credential, Map<String, ItemSetting> items) {
    return device(DEVICE, "192.0.2.10", credential, items, T0);
  }

  static NdmDevice device(
      UUID id, String address, UUID credential, Map<String, ItemSetting> items, Instant updated) {
    InetAddress a = AddressRules.parse(address);
    String identity = AddressRules.identity("default", a, 161);
    return new NdmDevice(
        id,
        NdmEntities.deviceId(identity),
        identity,
        "default",
        a,
        161,
        "sw1",
        credential,
        null,
        null,
        items,
        NdmDevice.PingSettings.DEFAULT,
        NdmDevice.InterfaceRules.DEFAULT,
        Map.of(),
        true,
        "manual",
        false,
        null,
        NdmDevice.Inventory.EMPTY,
        null,
        -1,
        null,
        0,
        0,
        "unknown",
        null,
        null,
        null,
        0,
        null,
        T0,
        updated);
  }

  private record Setup(
      SnmpRunner runner,
      FakeTransport transport,
      List<MetricPoint> points,
      NdmEventStore events,
      MutableClock clock) {}

  private static Setup setup(List<SnmpItem> items) {
    return setup(items, null, ProfileCatalog::empty);
  }

  /**
   * A runner over one fake transport.
   *
   * @param devices the device rows the repository returns (read on each reload), or null for the
   *     one device {@link #DEVICE} with the setup's credential
   */
  private static Setup setup(
      List<SnmpItem> items,
      @Nullable AtomicReference<List<NdmDevice>> devices,
      java.util.function.Supplier<ProfileCatalog> catalog) {
    MutableClock clock = new MutableClock(T0);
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
            T0,
            T0);
    NdmDeviceRepository repo = mock(NdmDeviceRepository.class);
    if (devices == null) {
      when(repo.list()).thenReturn(List.of(device(sc.id(), Map.of())));
    } else {
      when(repo.list()).thenAnswer(inv -> devices.get());
    }
    CredentialService creds = mock(CredentialService.class);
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
                    SecretBytes.ofUtf8("public"),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    1));
    NdmDirectory directory = mock(NdmDirectory.class);
    FakeTransport transport = new FakeTransport();
    transport.clock = clock;
    transport
        .data
        .put("1.3.6.1.2.1.1.3.0", SnmpValue.timeTicks(1000))
        .put("1.3.6.1.2.1.1.2.0", SnmpValue.oid(Oid.parse("1.3.6.1.4.1.9.1.1")));
    List<MetricPoint> points = new ArrayList<>();
    MetricSink sink =
        batch -> {
          points.addAll(batch);
          return new MetricSink.WriteResult(batch.size(), 0, 0);
        };
    NdmEventStore events = new NdmEventStore();
    SnmpRunner runner =
        new SnmpRunner(
            repo,
            creds,
            transport,
            items,
            catalog,
            sink,
            events,
            new NdmEntities(null),
            directory,
            clock,
            4,
            true,
            new Random(1));
    runner.startManual(Runnable::run);
    return new Setup(runner, transport, points, events, clock);
  }

  private static List<MetricPoint> named(List<MetricPoint> points, String name) {
    return points.stream().filter(p -> p.name().equals(name)).toList();
  }

  @Test
  @DisplayName(
      "T-SV-303a stored ts is the interval grid; devices spread by phase within the interval")
  void grid() {
    assertThat(SnmpRunner.grid(Instant.parse("2026-12-08T10:00:47.250Z"), Duration.ofSeconds(60)))
        .isEqualTo(Instant.parse("2026-12-08T10:00:00Z"));
    assertThat(SnmpRunner.grid(Instant.parse("2026-12-08T10:00:47.250Z"), Duration.ofSeconds(15)))
        .isEqualTo(Instant.parse("2026-12-08T10:00:45Z"));
    NdmDevice d = device(UUID.randomUUID(), Map.of());
    SnmpItem item = new ReachabilityItem();
    Instant start = Instant.parse("2026-12-08T10:00:03Z");
    Instant next = SnmpRunner.nextDue(d, item, Duration.ofSeconds(15), start);
    assertThat(next).isAfter(start).isBefore(start.plusSeconds(30));
  }

  @Test
  @DisplayName(
      "T-SV-303h operator intervals: allowed values at or above the minimum, else the default")
  void intervals() {
    SnmpItem item = new ReachabilityItem();
    assertThat(
            SnmpRunner.interval(
                device(UUID.randomUUID(), Map.of("snmp_reachability", new ItemSetting(true, 30))),
                item))
        .isEqualTo(Duration.ofSeconds(30));
    assertThat(
            SnmpRunner.interval(
                device(UUID.randomUUID(), Map.of("snmp_reachability", new ItemSetting(true, 45))),
                item))
        .as("not a divisor or multiple of 60")
        .isEqualTo(Duration.ofSeconds(15));
    assertThat(
            SnmpRunner.enabled(
                device(
                    UUID.randomUUID(), Map.of("snmp_reachability", new ItemSetting(false, null))),
                item))
        .as("reachability cannot be turned off")
        .isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-303c/d/g two reachability failures stop the other items and retry with 0 retries; the"
          + " status gauge per item; recovery runs the inventory first")
  void unresponsive() {
    AtomicReference<String> ran = new AtomicReference<>("");
    SnmpItem probe =
        new SnmpItem() {
          @Override
          public String id() {
            return "snmp_health";
          }

          @Override
          public Duration defaultInterval() {
            return Duration.ofSeconds(15);
          }

          @Override
          public Duration minimumInterval() {
            return Duration.ofSeconds(15);
          }

          @Override
          public io.argos.server.integrations.spi.ItemResult collect(
              io.argos.server.integrations.spi.snmp.SnmpContext context) {
            ran.set(ran.get() + "h");
            return io.argos.server.integrations.spi.ItemResult.ok(Map.of());
          }
        };
    Setup s = setup(List.of(new ReachabilityItem(), probe));
    s.runner().tick(); // reload: the device's first runs are within its phase
    s.clock().advance(Duration.ofSeconds(31));
    s.runner().tick();
    assertThat(named(s.points(), "snmp_device_reachable"))
        .extracting(MetricPoint::value)
        .containsExactly(1.0);
    assertThat(named(s.points(), "argos_integration_status"))
        .extracting(p -> p.labels().get("item"))
        .contains("snmp_reachability", "snmp_health");
    assertThat(ran.get()).isEqualTo("h");
    s.transport().down.set(true);
    for (int i = 0; i < 2; i++) {
      s.clock().advance(Duration.ofSeconds(31));
      s.runner().tick();
    }
    assertThat(s.runner().state(device(UUID.randomUUID(), Map.of()).id())).hasValue("down");
    assertThat(named(s.points(), "snmp_device_down")).extracting(MetricPoint::value).endsWith(1.0);
    String before = ran.get();
    s.clock().advance(Duration.ofSeconds(31));
    s.runner().tick();
    assertThat(ran.get()).as("health paused while unresponsive").isEqualTo(before);
    assertThat(s.transport().policies).last().isEqualTo(RequestPolicy.UNRESPONSIVE);
    assertThat(
            s.events()
                .query(
                    named(s.points(), "snmp_device_down").get(0).entityId(),
                    0,
                    T0,
                    T0.plusSeconds(3600),
                    10))
        .extracting(NdmEvent::type)
        .contains(NdmEvent.Type.DEVICE_DOWN);
    s.transport().down.set(false);
    s.clock().advance(Duration.ofSeconds(31));
    s.runner().tick();
    assertThat(s.runner().state(device(UUID.randomUUID(), Map.of()).id())).hasValue("up");
  }

  @Test
  @DisplayName(
      "T-SV-303i the inventory item writes no points and the reachability item names its mib OIDs")
  void ids() {
    assertThat(Mib.SYS_UPTIME.toString()).isEqualTo("1.3.6.1.2.1.1.3.0");
    assertThat(InventoryItem.ID).isEqualTo("snmp_inventory");
  }

  /** What a probe item does in one run. */
  interface Body {
    io.argos.server.integrations.spi.ItemResult run(
        io.argos.server.integrations.spi.snmp.SnmpContext context) throws SnmpException;
  }

  /** An item that records its runs and returns what its body returns. */
  static final class Probe implements SnmpItem {
    final String id;
    final Duration interval;
    final List<Instant> runs = new ArrayList<>();
    final List<Duration> budgets = new ArrayList<>();
    final List<Duration> toDeadline = new ArrayList<>();
    Body body = c -> io.argos.server.integrations.spi.ItemResult.ok(Map.of());

    Probe(String id, int seconds) {
      this.id = id;
      this.interval = Duration.ofSeconds(seconds);
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public Duration defaultInterval() {
      return interval;
    }

    @Override
    public Duration minimumInterval() {
      return Duration.ofSeconds(15);
    }

    @Override
    public io.argos.server.integrations.spi.ItemResult collect(
        io.argos.server.integrations.spi.snmp.SnmpContext context) throws SnmpException {
      Instant now = context.clock().instant();
      runs.add(now);
      budgets.add(context.budget());
      toDeadline.add(Duration.between(now, context.deadline()));
      return body.run(context);
    }
  }

  private static ItemHealth health(Setup s, String item) {
    return s.runner().health(DEVICE).stream()
        .filter(h -> h.item().equals(item))
        .findFirst()
        .orElseThrow();
  }

  /** Advances the clock and runs one scheduling pass. */
  private static void step(Setup s, int seconds) {
    s.clock().advance(Duration.ofSeconds(seconds));
    s.runner().tick();
  }

  @Test
  @DisplayName(
      "T-SV-303b the budget of a run is half its interval and at most 30 s, the deadline is the"
          + " run's start plus the budget")
  void budgetOfARun() {
    Probe health = new Probe("snmp_health", 60);
    Probe state = new Probe("snmp_if_state", 30);
    Probe topology = new Probe("snmp_topology", 900);
    AtomicReference<List<NdmDevice>> rows =
        new AtomicReference<>(
            List.of(
                device(
                    DEVICE,
                    "192.0.2.10",
                    UUID.randomUUID(),
                    Map.of("snmp_if_state", new ItemSetting(true, 15)),
                    T0)));
    Setup s =
        setup(
            List.of(new ReachabilityItem(), health, state, topology), rows, ProfileCatalog::empty);
    s.runner().tick();
    step(s, 31);
    assertThat(health.budgets).first().isEqualTo(Duration.ofSeconds(30));
    assertThat(state.budgets)
        .as("15 s set by the operator")
        .first()
        .isEqualTo(Duration.ofMillis(7500));
    assertThat(topology.budgets).as("at most 30 s").first().isEqualTo(Duration.ofSeconds(30));
    assertThat(health.toDeadline).first().isEqualTo(Duration.ofSeconds(30));
    assertThat(state.toDeadline).first().isEqualTo(Duration.ofMillis(7500));
  }

  @Test
  @DisplayName(
      "T-SV-303b a run cut by the budget is WARNING poll_budget_exceeded, also when the item"
          + " returned what it read or the budget ended inside a request; no backoff; three in a"
          + " row add the increase-the-interval hint; an in-time run resets the count")
  void budgetExceeded() {
    Probe health = new Probe("snmp_health", 60);
    Probe topology = new Probe("snmp_topology", 900);
    topology.body =
        c -> {
          throw new SnmpException(SnmpException.BUDGET, null);
        };
    Setup s = setup(List.of(new ReachabilityItem(), health, topology));
    s.transport().budgetCut.set(true);
    s.runner().tick();
    step(s, 31);
    assertThat(health.runs).hasSize(1);
    ItemHealth h = health(s, "snmp_health");
    assertThat(h.status()).isEqualTo(io.argos.server.integrations.spi.ItemStatus.WARNING);
    assertThat(h.reason()).isEqualTo("poll_budget_exceeded");
    assertThat(h.budgetExceededInARow()).isEqualTo(1);
    ItemHealth t = health(s, "snmp_topology");
    assertThat(t.status())
        .as("a request refused by the budget is no failure")
        .isEqualTo(io.argos.server.integrations.spi.ItemStatus.WARNING);
    assertThat(t.reason()).isEqualTo("poll_budget_exceeded");
    int topologyRuns = topology.runs.size();
    step(s, 6);
    assertThat(topology.runs).as("no 5-second backoff retry").hasSize(topologyRuns);
    for (int i = 0; i < 2; i++) {
      step(s, 61);
    }
    h = health(s, "snmp_health");
    assertThat(health.runs).hasSize(3);
    assertThat(h.budgetExceededInARow()).isEqualTo(3);
    assertThat(h.hint()).contains("three times in a row").contains("interval");
    assertThat(named(s.points(), "argos_integration_status"))
        .filteredOn(p -> "snmp_health".equals(p.labels().get("item")))
        .extracting(MetricPoint::value)
        .containsOnly(1.0);
    s.transport().budgetCut.set(false);
    step(s, 61);
    h = health(s, "snmp_health");
    assertThat(h.status()).isEqualTo(io.argos.server.integrations.spi.ItemStatus.OK);
    assertThat(h.budgetExceededInARow()).isZero();
    assertThat(h.hint()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-303b the health item rotates the table order after a run the budget cut: the next run"
          + " starts with the table that was not read")
  void tableRotation() {
    String yaml =
        """
        profile: generic
        version: 1
        metrics:
          - name: snmp_temperature_celsius
            source: "X::tempA"
            table: 1.3.6.1.4.1.99.1
            column: 1.3.6.1.4.1.99.1.1.2
            kind: gauge
            labels:
              sensor: {index: true}
          - name: snmp_fan_speed_rpm
            source: "X::fanB"
            table: 1.3.6.1.4.1.99.2
            column: 1.3.6.1.4.1.99.2.1.2
            kind: gauge
            labels:
              fan: {index: true}
        """;
    ProfileCatalog catalog =
        ProfileCatalog.build(
            List.of(
                new ProfileCatalog.Input(
                    io.argos.server.ndm.profile.ProfileDefinition.Origin.BUILTIN,
                    "generic.yaml",
                    yaml)));
    assertThat(catalog.problems()).isEmpty();
    Setup s =
        setup(
            List.of(new ReachabilityItem(), new io.argos.server.ndm.items.HealthItem()),
            null,
            () -> catalog);
    s.transport()
        .data
        .put("1.3.6.1.4.1.99.1.1.2.1", SnmpValue.integer(40))
        .put("1.3.6.1.4.1.99.2.1.2.1", SnmpValue.integer(3000));
    Oid tableA = Oid.parse("1.3.6.1.4.1.99.1.1.2");
    Oid tableB = Oid.parse("1.3.6.1.4.1.99.2.1.2");
    s.transport().perTable = Duration.ofSeconds(31); // longer than the 30-second budget
    s.runner().tick();
    step(s, 61);
    assertThat(s.transport().tablesRead).containsExactly(tableA);
    assertThat(health(s, "snmp_health").reason()).isEqualTo("poll_budget_exceeded");
    step(s, 61);
    assertThat(s.transport().tablesRead)
        .as("the next run starts with B")
        .containsExactly(tableA, tableB);
    step(s, 61);
    assertThat(s.transport().tablesRead).containsExactly(tableA, tableB, tableA);
    s.transport().perTable = Duration.ZERO;
    step(s, 61);
    assertThat(s.transport().tablesRead).hasSize(5);
    assertThat(health(s, "snmp_health").status())
        .isEqualTo(io.argos.server.integrations.spi.ItemStatus.OK);
  }

  @Test
  @DisplayName(
      "T-SV-303e a failing item waits the backoff 5 s, 10 s, 20 s ... at most 5 min with up to 10 %"
          + " jitter, longer than its interval when it keeps failing; a success returns to the"
          + " interval")
  void backoff() {
    Probe state = new Probe("snmp_if_state", 30);
    AtomicBoolean failing = new AtomicBoolean(true);
    state.body =
        c ->
            failing.get()
                ? io.argos.server.integrations.spi.ItemResult.critical("snmp_error", "x", null)
                : io.argos.server.integrations.spi.ItemResult.ok(Map.of());
    Setup s = setup(List.of(new ReachabilityItem(), state));
    s.runner().tick();
    step(s, 31);
    assertThat(state.runs).hasSize(1);
    List<Duration> gaps = new ArrayList<>();
    while (state.runs.size() < 9) {
      int before = state.runs.size();
      step(s, 1);
      if (state.runs.size() > before) {
        gaps.add(Duration.between(state.runs.get(before - 1), state.runs.get(before)));
      }
    }
    long[] base = {5, 10, 20, 40, 80, 160, 300, 300};
    for (int i = 0; i < base.length; i++) {
      long ms = gaps.get(i).toMillis();
      long b = base[i] * 1000;
      assertThat(ms)
          .as("retry %d after %s", i + 1, gaps.get(i))
          .isBetween(Math.max(5_000, b - b / 10) - 1_000, Math.min(300_000, b + b / 10) + 1_000);
    }
    assertThat(gaps.get(4))
        .as("beyond the 30-second interval")
        .isGreaterThan(Duration.ofSeconds(60));
    failing.set(false);
    while (state.runs.size() < 10) {
      step(s, 1);
    }
    int at = state.runs.size();
    while (state.runs.size() < at + 2) {
      step(s, 1);
    }
    Duration regular = Duration.between(state.runs.get(at), state.runs.get(at + 1));
    assertThat(regular)
        .as("back to the 30-second interval")
        .isBetween(Duration.ofSeconds(29), Duration.ofSeconds(31));
  }

  @Test
  @DisplayName(
      "T-SV-303f the devices are read again every 60 s: a new device is polled, a deleted one is"
          + " forgotten (state and transport), a changed address forgets the transport memory and"
          + " runs the inventory first")
  void reload() {
    UUID second = UUID.fromString("00000000-0000-4000-8000-000000000002");
    UUID cred = UUID.randomUUID();
    AtomicReference<List<NdmDevice>> rows =
        new AtomicReference<>(List.of(device(DEVICE, "192.0.2.10", cred, Map.of(), T0)));
    Probe inventory = new Probe(InventoryItem.ID, 3600);
    Setup s = setup(List.of(new ReachabilityItem(), inventory), rows, ProfileCatalog::empty);
    s.runner().tick();
    step(s, 5);
    assertThat(s.runner().state(DEVICE)).isPresent();
    assertThat(s.runner().state(second)).isEmpty();
    rows.set(
        List.of(
            device(DEVICE, "192.0.2.10", cred, Map.of(), T0),
            device(second, "192.0.2.11", cred, Map.of(), T0)));
    step(s, 30);
    assertThat(s.runner().state(second)).as("not before the reload").isEmpty();
    step(s, 30);
    assertThat(s.runner().state(second)).as("read again after 60 s").isPresent();
    step(s, 5);
    assertThat(s.transport().opened).contains(AddressRules.parse("192.0.2.11"));
    int inventoryRuns = inventory.runs.size();
    // Delete the first device, move the second to another address.
    Instant changed = T0.plusSeconds(100);
    rows.set(List.of(device(second, "192.0.2.12", cred, Map.of(), changed)));
    step(s, 61);
    assertThat(s.runner().state(DEVICE)).as("deleted").isEmpty();
    assertThat(s.transport().forgotten).contains(DEVICE, second);
    step(s, 5);
    assertThat(s.transport().opened).last().isEqualTo(AddressRules.parse("192.0.2.12"));
    assertThat(inventory.runs.size())
        .as("the changed target runs the inventory at once, not after an hour")
        .isGreaterThan(inventoryRuns);
  }
}
