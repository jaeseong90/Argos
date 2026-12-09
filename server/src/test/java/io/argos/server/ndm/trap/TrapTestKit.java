/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.DeviceDirectory.DeviceRef;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.NdmPrivacy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/** Shared pieces of the trap reception unit tests (docs/24 section 8; loopback only). */
public final class TrapTestKit {

  private static final SecureRandom RANDOM = new SecureRandom();

  private TrapTestKit() {}

  /** A random secret of one run (never a fixed test password, SEC-120). */
  public static String secret(String prefix) {
    byte[] b = new byte[12];
    RANDOM.nextBytes(b);
    return prefix + HexFormat.of().formatHex(b);
  }

  /** An IPv4 literal. */
  public static InetAddress ip(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(e);
    }
  }

  /** A v2c trap credential (also authenticates v1 traps) for {@code scope}. */
  public static SnmpCredential community(String community, String... scope) {
    return new SnmpCredential(
        UUID.randomUUID(),
        "trap-v2c",
        SnmpVersion.V2C,
        false,
        true,
        ranges(scope),
        SecretBytes.ofUtf8(community),
        null,
        null,
        null,
        null,
        null,
        null,
        100);
  }

  /** A v3 trap credential for {@code 127.0.0.0/8}. */
  public static SnmpCredential v3(
      String user,
      AuthProtocol auth,
      String authPassphrase,
      @Nullable PrivProtocol priv,
      @Nullable String privPassphrase) {
    return new SnmpCredential(
        UUID.randomUUID(),
        "trap-v3",
        SnmpVersion.V3,
        false,
        true,
        ranges("127.0.0.0/8"),
        null,
        user,
        auth,
        SecretBytes.ofUtf8(authPassphrase),
        priv,
        privPassphrase == null ? null : SecretBytes.ofUtf8(privPassphrase),
        null,
        100);
  }

  private static List<AddressRange> ranges(String... scope) {
    List<AddressRange> r = new ArrayList<>();
    for (String s : scope) {
      r.add(AddressRange.parse(s));
    }
    return r;
  }

  /** A device of the directory. */
  public static DeviceRef device(long entityId, String address, @Nullable String engineIdHex) {
    return new DeviceRef(
        UUID.randomUUID(),
        entityId,
        "default:" + address + ":161",
        "default",
        ip(address),
        161,
        "dev-" + entityId,
        engineIdHex,
        true);
  }

  /** A v2c notification from {@code source}. */
  public static ReceivedTrap v2c(Instant at, String source, String trapOid, List<VarBind> vbs) {
    return new ReceivedTrap(
        at,
        ip(source),
        40000,
        TrapVersion.V2C,
        UUID.randomUUID(),
        null,
        false,
        false,
        Oid.parse(trapOid),
        1234L,
        null,
        vbs,
        false);
  }

  /** A fixed clock. */
  public static Clock clock(Instant at) {
    return Clock.fixed(at, ZoneOffset.UTC);
  }

  /** A directory of fixed devices. */
  public static final class Directory implements DeviceDirectory {
    private final Map<String, DeviceRef> byEngine = new HashMap<>();
    private final Map<InetAddress, List<DeviceRef>> byManagement = new HashMap<>();
    private final Map<InetAddress, List<DeviceRef>> byInterface = new HashMap<>();

    /** Adds a device (by its management address and engine ID). */
    public Directory add(DeviceRef d) {
      byManagement.computeIfAbsent(d.address(), k -> new ArrayList<>()).add(d);
      if (d.engineIdHex() != null) {
        byEngine.put(d.engineIdHex(), d);
      }
      return this;
    }

    /** Adds an IP-MIB interface address of {@code d}. */
    public Directory interfaceAddress(DeviceRef d, String address) {
      byInterface.computeIfAbsent(ip(address), k -> new ArrayList<>()).add(d);
      return this;
    }

    @Override
    public Optional<DeviceRef> byEngineId(String engineIdHex) {
      return Optional.ofNullable(byEngine.get(engineIdHex));
    }

    @Override
    public List<DeviceRef> byManagementAddress(InetAddress address) {
      return byManagement.getOrDefault(address, List.of());
    }

    @Override
    public List<DeviceRef> byInterfaceAddress(InetAddress address) {
      return byInterface.getOrDefault(address, List.of());
    }

    @Override
    public Optional<DeviceRef> byDeviceId(UUID deviceId) {
      return byManagement.values().stream()
          .flatMap(List::stream)
          .filter(d -> d.deviceId().equals(deviceId))
          .findFirst();
    }

    @Override
    public Optional<DeviceRef> byEntityId(long entityId) {
      return byManagement.values().stream()
          .flatMap(List::stream)
          .filter(d -> d.entityId() == entityId)
          .findFirst();
    }

    @Override
    public long generation() {
      return 1;
    }
  }

  /** Records rows, events, poll requests and metric points. */
  public static final class Recorder implements TrapSink, NdmSink, SnmpPollTrigger, MetricSink {
    public final List<TrapRecord> rows = new CopyOnWriteArrayList<>();
    public final List<NdmEvent> events = new CopyOnWriteArrayList<>();
    public final List<String> polls = new CopyOnWriteArrayList<>();
    public final List<MetricPoint> points = new CopyOnWriteArrayList<>();

    @Override
    public boolean add(TrapRecord record) {
      rows.add(record);
      return true;
    }

    @Override
    public void event(NdmEvent event) {
      events.add(event);
    }

    @Override
    public void requestInventory(UUID deviceId, Cause cause) {
      polls.add("inventory:" + deviceId + ":" + cause);
    }

    @Override
    public void requestInterfaceState(UUID deviceId) {
      polls.add("if_state:" + deviceId);
    }

    @Override
    public WriteResult write(List<MetricPoint> p) {
      points.addAll(p);
      return new WriteResult(p.size(), 0, 0);
    }
  }

  /** A processor over {@code directory} with the built-in definitions and no gateway. */
  public static TrapProcessor processor(
      DeviceDirectory directory,
      @Nullable InetAddress gateway,
      TrapDefinitions definitions,
      Recorder recorder,
      TrapCounters counters,
      NdmPrivacy.Mode varbindMode,
      Clock clock) {
    return new TrapProcessor(
        definitions,
        new TrapMatcher(() -> directory, gateway),
        new UnmatchedSources(),
        recorder,
        counters,
        () -> varbindMode,
        recorder,
        recorder,
        recorder,
        clock);
  }

  /** The built-in definitions and no overrides. */
  public static TrapDefinitions builtin() {
    TrapDefinitions d = new TrapDefinitions(null, null);
    d.refresh();
    return d;
  }
}
