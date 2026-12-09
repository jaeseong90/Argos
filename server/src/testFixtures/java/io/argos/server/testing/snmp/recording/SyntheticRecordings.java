/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp.recording;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.ndm.profile.LabelDef;
import io.argos.server.ndm.profile.MetadataDef;
import io.argos.server.ndm.profile.MetricDef;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.ndm.profile.ResolvedProfile;
import io.argos.server.testing.snmp.Snmprec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Synthetic device recordings for the built-in profiles (docs/24 section 16.1, T-SV-353): a
 * deterministic generator that writes, for one profile and a seed, every OID the profile's metrics
 * and metadata read and the OIDs the built-in items read (system group, SNMP engine, IF-MIB,
 * IP-MIB, ENTITY-MIB, LLDP-MIB, CDP), as {@code .snmprec} text.
 *
 * <p>The values are invented: they are derived from the seed and the profile definition, never
 * recorded from a device or taken from third-party recordings (ADR-0011 C-307 (13)). Addresses are
 * documentation ranges (RFC 5737), MAC addresses are locally administered, names end in {@code
 * example.net}.
 *
 * <p>Scenarios give the states the poller must handle, at a 60-second step: counters that increase
 * ({@link Scenario#STEADY}), a 32-bit interface counter that wraps between step 0 and step 1
 * ({@link Scenario#COUNTER32_WRAP}), a restart before step 1 (sysUpTime falls, snmpEngineBoots
 * grows, counters restart: {@link Scenario#REBOOT}), interfaces renumbered from step 1 on (same
 * names, new ifIndex: {@link Scenario#RENUMBER}) and a link that goes down at step 1 ({@link
 * Scenario#LINK_DOWN}).
 */
public final class SyntheticRecordings {

  /** The seed of the committed recordings ({@code test/ndm/recordings}). */
  public static final long DEFAULT_SEED = 307L;

  /** Seconds between two steps. */
  public static final int INTERVAL_SECONDS = 60;

  /** The ifIndex offset of {@link Scenario#RENUMBER} from step 1 on. */
  public static final int RENUMBER_OFFSET = 100;

  /**
   * The interface that wraps ({@link Scenario#COUNTER32_WRAP}) or goes down ({@link
   * Scenario#LINK_DOWN}).
   */
  public static final int SCENARIO_PORT_WRAP = 1;

  /** The port that goes down in {@link Scenario#LINK_DOWN}. */
  public static final int SCENARIO_PORT_DOWN = 2;

  private static final long TWO_32 = 1L << 32;
  private static final long MAX_UNSIGNED_32 = TWO_32 - 1;

  static final Oid SYS_DESCR = Oid.parse("1.3.6.1.2.1.1.1.0");
  static final Oid SYS_OBJECT_ID = Oid.parse("1.3.6.1.2.1.1.2.0");
  static final Oid SYS_UP_TIME = Oid.parse("1.3.6.1.2.1.1.3.0");
  static final Oid ENGINE_BOOTS = Oid.parse("1.3.6.1.6.3.10.2.1.2.0");
  static final Oid IF_ENTRY = Oid.parse("1.3.6.1.2.1.2.2.1");
  static final Oid IFX_ENTRY = Oid.parse("1.3.6.1.2.1.31.1.1.1");
  private static final Oid ENT_PHYSICAL_ENTRY = Oid.parse("1.3.6.1.2.1.47.1.1.1.1");
  private static final Oid ENT_PHYSICAL_CLASS = ENT_PHYSICAL_ENTRY.append(5);
  private static final Oid ENTITY_SENSOR_TABLE = Oid.parse("1.3.6.1.2.1.99.1.1");
  private static final Pattern INTEGER = Pattern.compile("-?\\d{1,9}");
  private static final Pattern OID_TEXT = Pattern.compile("\\d+(\\.\\d+){2,}");

  /** Row count of a table when two rows per group would not fit its meaning. */
  private static final Map<String, Integer> ROWS = Map.of("1.3.6.1.4.1.2021.10", 3);

  /** Label texts per row of a column (realistic names where the profile extracts from them). */
  private static final Map<String, List<String>> TEXTS =
      Map.ofEntries(
          Map.entry("1.3.6.1.4.1.2021.10.1.2", List.of("Load-1", "Load-5", "Load-15")),
          Map.entry(
              "1.3.6.1.2.1.25.2.3.1.3",
              List.of("Physical memory", "Shared memory", "/", "/var", "/boot", "/srv")),
          Map.entry(
              "1.3.6.1.4.1.2636.3.1.13.1.5", List.of("Routing Engine 0", "FPC: MPC 3D @ 0/*/*")),
          Map.entry("1.3.6.1.4.1.9.9.48.1.1.1.2", List.of("Processor", "I/O")),
          Map.entry("1.3.6.1.4.1.9.9.13.1.3.1.2", List.of("Inlet Temp Sensor", "CPU Temp Sensor")),
          Map.entry("1.3.6.1.4.1.9.9.13.1.4.1.2", List.of("Switch 1 - FAN 1", "Switch 1 - FAN 2")),
          Map.entry(
              "1.3.6.1.4.1.9.9.13.1.5.1.2",
              List.of("Switch 1 - Power Supply A", "Switch 1 - Power Supply B")),
          Map.entry(
              "1.3.6.1.4.1.3375.2.2.10.13.2.1.1", List.of("/Common/vs_web", "/Common/vs_api")),
          Map.entry("1.3.6.1.4.1.6574.2.1.1.2", List.of("Disk 1", "Disk 2")),
          Map.entry("1.3.6.1.4.1.6574.3.1.1.2", List.of("Volume 1", "Storage Pool 1")));

  /** Raw values of value-mapped and changing columns: the healthy state. Per row when a list. */
  private static final Map<String, List<String>> VALUES =
      Map.ofEntries(
          Map.entry("1.3.6.1.2.1.33.1.4.1.0", List.of("3")),
          Map.entry("1.3.6.1.4.1.318.1.1.1.4.1.1.0", List.of("2")),
          Map.entry("1.3.6.1.4.1.318.1.1.1.2.2.4.0", List.of("1")),
          Map.entry("1.3.6.1.4.1.2636.3.4.2.3.1.0", List.of("2")),
          Map.entry("1.3.6.1.4.1.9.9.147.1.2.1.1.1.3", List.of("9", "10")),
          Map.entry("1.3.6.1.4.1.25461.2.1.2.1.11.0", List.of("active")),
          Map.entry("1.3.6.1.4.1.2620.1.5.6.0", List.of("Active")),
          Map.entry("1.3.6.1.4.1.2620.1.5.101.0", List.of("0")),
          Map.entry("1.3.6.1.4.1.3375.2.1.14.3.1.0", List.of("4")),
          Map.entry("1.3.6.1.4.1.3375.2.1.14.1.1.0", List.of("3")),
          Map.entry("1.3.6.1.4.1.12356.101.13.2.1.1.12", List.of("1")),
          Map.entry("1.3.6.1.4.1.12356.101.13.1.1.0", List.of("3")),
          Map.entry("1.3.6.1.4.1.3375.2.2.10.13.2.1.2", List.of("1")),
          Map.entry("1.3.6.1.2.1.15.3.1.9", List.of("64512", "64513")),
          Map.entry("1.3.6.1.4.1.318.1.1.1.3.2.5.0", List.of("1")),
          Map.entry("1.3.6.1.4.1.2636.3.4.2.3.2.0", List.of("0")),
          Map.entry("1.3.6.1.4.1.2636.3.4.2.2.2.0", List.of("0")),
          Map.entry("1.3.6.1.2.1.33.1.6.1.0", List.of("0")));

  /** SNMP types where the generic choice is not the MIB's. */
  private static final Map<String, SnmpValue.Type> TYPES =
      Map.ofEntries(
          Map.entry("1.3.6.1.4.1.318.1.1.1.2.2.3.0", SnmpValue.Type.TIMETICKS),
          Map.entry("1.3.6.1.2.1.15.3.1.16", SnmpValue.Type.GAUGE32),
          Map.entry("1.3.6.1.2.1.25.2.3.1.4", SnmpValue.Type.INTEGER),
          Map.entry("1.3.6.1.2.1.25.2.3.1.5", SnmpValue.Type.INTEGER),
          Map.entry("1.3.6.1.2.1.25.2.3.1.6", SnmpValue.Type.INTEGER),
          Map.entry("1.3.6.1.2.1.25.3.3.1.2", SnmpValue.Type.INTEGER),
          Map.entry("1.3.6.1.4.1.2021.4.5", SnmpValue.Type.INTEGER),
          Map.entry("1.3.6.1.4.1.2021.4.6", SnmpValue.Type.INTEGER),
          Map.entry("1.3.6.1.4.1.2021.10.1.5", SnmpValue.Type.INTEGER));

  /** Metadata strings (scalars a profile reads only for metadata). */
  private static final Map<String, String> METADATA =
      Map.ofEntries(
          Map.entry("1.3.6.1.4.1.12356.101.4.1.1.0", "v7.2.8,build1639,240313 (GA.F)"),
          Map.entry("1.3.6.1.4.1.12356.100.1.1.1.0", "FG100FTK00000001"),
          Map.entry("1.3.6.1.4.1.25461.2.1.2.1.1.0", "10.2.9"),
          Map.entry("1.3.6.1.4.1.25461.2.1.2.1.3.0", "000000000001"),
          Map.entry("1.3.6.1.4.1.25461.2.2.1.0", "PA-3220"),
          Map.entry("1.3.6.1.4.1.2620.1.6.4.1.0", "R81.20"),
          Map.entry("1.3.6.1.4.1.3375.2.1.4.2.0", "16.1.4.1"),
          Map.entry("1.3.6.1.4.1.3375.2.1.3.5.2.0", "BIG-IP i5800"),
          Map.entry("1.3.6.1.4.1.3375.2.1.3.3.3.0", "chs000001s"),
          Map.entry("1.3.6.1.4.1.674.10892.5.1.1.8.0", "7.00.00.00"),
          Map.entry("1.3.6.1.4.1.674.10892.5.1.3.12.0", "PowerEdge R750"),
          Map.entry("1.3.6.1.4.1.674.10892.5.1.3.2.0", "SYN0001"),
          Map.entry("1.3.6.1.4.1.6574.1.5.1.0", "DS920+"),
          Map.entry("1.3.6.1.4.1.6574.1.5.2.0", "2000SYN000001"),
          Map.entry("1.3.6.1.4.1.6574.1.5.3.0", "DSM 7.2-64570"),
          Map.entry("1.3.6.1.4.1.318.1.1.1.1.1.1.0", "Smart-UPS 1500"),
          Map.entry("1.3.6.1.4.1.318.1.1.1.1.2.3.0", "AS0000000001"),
          Map.entry("1.3.6.1.4.1.318.1.1.1.1.2.1.0", "UPS 09.6 (ID18)"),
          Map.entry("1.3.6.1.2.1.33.1.1.2.0", "Synthetic UPS 3000"),
          Map.entry("1.3.6.1.2.1.33.1.1.4.0", "2.4.1"),
          Map.entry("1.3.6.1.2.1.25.3.2.1.3.1", "Synthetic P-1000 Printer"),
          Map.entry("1.3.6.1.2.1.43.5.1.1.17.1", "PRN0000000001"));

  /** The scenarios of a recording. */
  public enum Scenario {
    /** Counters increase at a fixed rate. */
    STEADY,
    /** ifInOctets and ifOutOctets of port 1 wrap between step 0 and step 1. */
    COUNTER32_WRAP,
    /** The device restarts before step 1. */
    REBOOT,
    /** ifIndex values grow by {@link #RENUMBER_OFFSET} from step 1 on; names stay. */
    RENUMBER,
    /** Port 2 goes oper down at step 1. */
    LINK_DOWN;

    /** The file-name form ({@code counter32-wrap}). */
    public String key() {
      return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
  }

  private final ProfileCatalog catalog;

  /** A generator for the profiles of {@code catalog}. */
  public SyntheticRecordings(ProfileCatalog catalog) {
    this.catalog = catalog;
  }

  /**
   * The values of a synthetic device for {@code profile}.
   *
   * @throws IllegalArgumentException for an unknown profile or a negative step
   */
  public SortedMap<Oid, SnmpValue> generate(
      String profile, long seed, Scenario scenario, int step) {
    ResolvedProfile p =
        catalog
            .get(profile)
            .orElseThrow(() -> new IllegalArgumentException("unknown profile " + profile));
    if (step < 0) {
      throw new IllegalArgumentException("step must not be negative");
    }
    return new Generation(p, DeviceTemplates.of(profile), seed, scenario, step).run();
  }

  /** The recording as {@code .snmprec} text with the header of {@link #header}. */
  public String snmprec(String profile, long seed, Scenario scenario, int step) {
    return header(profile, seed, scenario, step)
        + Snmprec.write(generate(profile, seed, scenario, step));
  }

  /** The comment lines that open every generated recording (licence and origin). */
  public static String header(String profile, long seed, Scenario scenario, int step) {
    return "# SPDX-License-Identifier: Apache-2.0\n"
        + "# Synthetic SNMP recording of the Argos profile '"
        + profile
        + "' (seed "
        + seed
        + ", scenario "
        + scenario.key()
        + ", step "
        + step
        + ").\n"
        + "# Self-generated by io.argos.server.testing.snmp.recording.SyntheticRecordings: every"
        + " value is invented;\n"
        + "# nothing is recorded from a device or taken from third-party data.\n";
  }

  /** The file name of the committed recording of {@code profile}. */
  public static String fileName(String profile) {
    return profile + ".snmprec";
  }

  // --- one recording ---------------------------------------------------------------------------

  private static final class Generation {
    private final ResolvedProfile profile;
    private final DeviceTemplates.Template template;
    private final long seed;
    private final Scenario scenario;
    private final int step;
    private final Set<String> chain;
    private final boolean rebooted;
    private final boolean renumbered;
    private final TreeMap<Oid, SnmpValue> out = new TreeMap<>();
    private final TreeMap<Integer, Entity> entities = new TreeMap<>();
    private final Map<Integer, Integer> perClass = new TreeMap<>();
    private int nextEntity = 2;

    Generation(
        ResolvedProfile profile,
        DeviceTemplates.Template template,
        long seed,
        Scenario scenario,
        int step) {
      this.profile = profile;
      this.template = template;
      this.seed = seed;
      this.scenario = scenario;
      this.step = step;
      this.chain = new HashSet<>(profile.chain());
      this.rebooted = scenario == Scenario.REBOOT && step >= 1;
      this.renumbered = scenario == Scenario.RENUMBER && step >= 1;
    }

    SortedMap<Oid, SnmpValue> run() {
      system();
      if (chain.contains("entity")) {
        baseEntities();
      }
      profileMetrics();
      if (chain.contains("if-mib")) {
        interfaces();
      }
      if (chain.contains("ip-mib")) {
        addresses();
      }
      if (chain.contains("lldp")) {
        lldp();
      }
      if (chain.contains("cdp")) {
        cdp();
      }
      if (!entities.isEmpty()) {
        entityTable();
      }
      metadata();
      return out;
    }

    // --- randomness: one stream per key, so values do not depend on generation order ---

    private SplittableRandom random(String key) {
      long h = 0xcbf29ce484222325L;
      for (byte b : (profile.name() + "|" + key).getBytes(StandardCharsets.UTF_8)) {
        h ^= b & 0xff;
        h *= 0x100000001b3L;
      }
      return new SplittableRandom(seed * 0x9E3779B97F4A7C15L ^ h);
    }

    private long between(String key, long lo, long hi) {
      return random(key).nextLong(lo, hi + 1);
    }

    // --- system group and engine ---

    private long uptimeTicks() {
      if (rebooted) {
        return 3_000L + (step - 1) * INTERVAL_SECONDS * 100L;
      }
      long base = between("uptime-days", 20, 400) * 8_640_000L;
      return (base + step * INTERVAL_SECONDS * 100L) % TWO_32;
    }

    private void system() {
      put("1.3.6.1.2.1.1.1.0", SnmpValue.text(template.sysDescr()));
      put("1.3.6.1.2.1.1.2.0", SnmpValue.oid(Oid.parse(template.sysObjectId())));
      out.put(SYS_UP_TIME, SnmpValue.timeTicks(uptimeTicks()));
      put("1.3.6.1.2.1.1.4.0", SnmpValue.text("Network Operations <noc@example.net>"));
      put("1.3.6.1.2.1.1.5.0", SnmpValue.text(template.sysName()));
      put("1.3.6.1.2.1.1.6.0", SnmpValue.text("Example DC, Row 1, Rack 7"));
      put("1.3.6.1.2.1.1.7.0", SnmpValue.integer(72));
      // RFC 3411 format: enterprise 32473 (documentation) with the high bit, then octets (5).
      byte[] engineId = new byte[12];
      engineId[0] = (byte) 0x80;
      engineId[1] = 0x00;
      engineId[2] = 0x7e;
      engineId[3] = (byte) 0xd9;
      engineId[4] = 0x05;
      SplittableRandom r = random("engine-id");
      for (int i = 5; i < engineId.length; i++) {
        engineId[i] = (byte) r.nextInt(256);
      }
      put("1.3.6.1.6.3.10.2.1.1.0", SnmpValue.octets(engineId));
      long boots = between("engine-boots", 1, 40) + (rebooted ? 1 : 0);
      out.put(ENGINE_BOOTS, SnmpValue.integer((int) boots));
      put("1.3.6.1.6.3.10.2.1.3.0", SnmpValue.integer((int) (uptimeTicks() / 100)));
      put("1.3.6.1.6.3.10.2.1.4.0", SnmpValue.integer(1500));
      if (chain.contains("host-resources")) {
        put("1.3.6.1.2.1.25.1.1.0", SnmpValue.timeTicks(uptimeTicks()));
      }
    }

    // --- interfaces ---

    private record Port(int number, String name, int type, long speedMbps, String alias) {}

    private List<Port> ports() {
      List<Port> list = new ArrayList<>();
      for (int n = 1; n <= template.ports(); n++) {
        String name =
            template
                .ifName()
                .replace("{n0}", Integer.toString(n - 1))
                .replace("{n}", Integer.toString(n));
        String alias =
            n == 1 ? "Uplink to core (circuit EXAMPLE-0001)" : n == 2 ? "Server rack A7" : "";
        list.add(new Port(n, name, 6, template.speedMbps(), alias));
      }
      list.add(new Port(template.ports() + 1, "lo", 24, 0, ""));
      return list;
    }

    private int ifIndex(Port p) {
      return p.number() + (renumbered ? RENUMBER_OFFSET : 0);
    }

    private boolean adminUp(Port p) {
      return p.type() == 24 || p.number() < template.ports() || template.ports() == 1;
    }

    private boolean operUp(Port p) {
      if (p.type() == 24) {
        return true;
      }
      if (scenario == Scenario.LINK_DOWN && step >= 1 && p.number() == SCENARIO_PORT_DOWN) {
        return false;
      }
      // The last two ports of a device with more than two: one never connected, one disabled.
      return template.ports() <= 2 || p.number() < template.ports() - 1;
    }

    /** Bytes per second of a port's input or output. */
    private long rate(Port p, String direction) {
      boolean upAtStart =
          p.type() != 24 && (template.ports() <= 2 || p.number() < template.ports() - 1);
      if (!upAtStart) {
        return 0;
      }
      long max = Math.max(1, p.speedMbps() * 1_000_000L / 8 / 20);
      return between("rate|" + p.number() + "|" + direction, max / 10, max);
    }

    private void interfaces() {
      List<Port> ports = ports();
      put("1.3.6.1.2.1.2.1.0", SnmpValue.integer(ports.size()));
      long uptime = uptimeTicks();
      long tableChange = renumbered ? Math.max(0, uptime - 1_000) : Math.min(uptime, 4_000);
      put("1.3.6.1.2.1.31.1.5.0", SnmpValue.timeTicks(tableChange));
      for (Port p : ports) {
        int index = ifIndex(p);
        boolean wrap = scenario == Scenario.COUNTER32_WRAP && p.number() == SCENARIO_PORT_WRAP;
        boolean frozen =
            scenario == Scenario.LINK_DOWN && step >= 1 && p.number() == SCENARIO_PORT_DOWN;
        long rateIn = rate(p, "in");
        long rateOut = rate(p, "out");
        int counterStep = frozen ? 0 : step;
        long hcIn = counterAt("hc-in|" + p.number(), rateIn, wrap, counterStep);
        long hcOut = counterAt("hc-out|" + p.number(), rateOut, wrap, counterStep);
        long pktIn = counterAt("pkt-in|" + p.number(), rateIn / 800, false, counterStep);
        long pktOut = counterAt("pkt-out|" + p.number(), rateOut / 800, false, counterStep);
        long mcIn = counterAt("mc-in|" + p.number(), rateIn > 0 ? 3 : 0, false, counterStep);
        long mcOut = counterAt("mc-out|" + p.number(), rateOut > 0 ? 2 : 0, false, counterStep);
        long bcIn = counterAt("bc-in|" + p.number(), rateIn > 0 ? 1 : 0, false, counterStep);
        long bcOut = counterAt("bc-out|" + p.number(), rateOut > 0 ? 1 : 0, false, counterStep);
        long errIn = counterAt("err-in|" + p.number(), 0, false, counterStep) % 1000;
        long errOut = counterAt("err-out|" + p.number(), 0, false, counterStep) % 1000;
        long discIn = counterAt("disc-in|" + p.number(), 0, false, counterStep) % 1000;
        long discOut = counterAt("disc-out|" + p.number(), 0, false, counterStep) % 1000;
        long speedBits = p.speedMbps() * 1_000_000L;
        ifCol(1, index, SnmpValue.integer(index));
        ifCol(2, index, SnmpValue.text(p.name()));
        ifCol(3, index, SnmpValue.integer(p.type()));
        ifCol(4, index, SnmpValue.integer(p.type() == 24 ? 65_536 : 1_500));
        ifCol(5, index, SnmpValue.gauge32(Math.min(speedBits, MAX_UNSIGNED_32)));
        ifCol(6, index, SnmpValue.octets(p.type() == 24 ? new byte[0] : mac(0x10, p.number())));
        ifCol(7, index, SnmpValue.integer(adminUp(p) ? 1 : 2));
        ifCol(8, index, SnmpValue.integer(operUp(p) ? 1 : 2));
        long lastChange = frozen ? Math.max(0, uptimeTicks() - 3_000) : Math.min(uptime, 5_000);
        ifCol(9, index, SnmpValue.timeTicks(lastChange));
        ifCol(10, index, SnmpValue.counter32(hcIn % TWO_32));
        ifCol(11, index, SnmpValue.counter32(pktIn % TWO_32));
        ifCol(13, index, SnmpValue.counter32(discIn));
        ifCol(14, index, SnmpValue.counter32(errIn));
        ifCol(16, index, SnmpValue.counter32(hcOut % TWO_32));
        ifCol(17, index, SnmpValue.counter32(pktOut % TWO_32));
        ifCol(19, index, SnmpValue.counter32(discOut));
        ifCol(20, index, SnmpValue.counter32(errOut));
        ifxCol(1, index, SnmpValue.text(p.name()));
        ifxCol(2, index, SnmpValue.counter32(mcIn % TWO_32));
        ifxCol(3, index, SnmpValue.counter32(bcIn % TWO_32));
        ifxCol(4, index, SnmpValue.counter32(mcOut % TWO_32));
        ifxCol(5, index, SnmpValue.counter32(bcOut % TWO_32));
        ifxCol(6, index, SnmpValue.counter64(hcIn));
        ifxCol(7, index, SnmpValue.counter64(pktIn));
        ifxCol(8, index, SnmpValue.counter64(mcIn));
        ifxCol(9, index, SnmpValue.counter64(bcIn));
        ifxCol(10, index, SnmpValue.counter64(hcOut));
        ifxCol(11, index, SnmpValue.counter64(pktOut));
        ifxCol(12, index, SnmpValue.counter64(mcOut));
        ifxCol(13, index, SnmpValue.counter64(bcOut));
        ifxCol(14, index, SnmpValue.integer(p.type() == 24 ? 2 : 1));
        ifxCol(15, index, SnmpValue.gauge32(p.speedMbps()));
        ifxCol(16, index, SnmpValue.integer(2));
        ifxCol(17, index, SnmpValue.integer(p.type() == 24 ? 2 : 1));
        ifxCol(18, index, SnmpValue.text(p.alias()));
        ifxCol(19, index, SnmpValue.timeTicks(0));
      }
    }

    /** A counter that grows by {@code perSecond}, honouring the scenario, at {@code atStep}. */
    private long counterAt(String key, long perSecond, boolean wrap, int atStep) {
      if (rebooted) {
        return perSecond * 30 + perSecond * INTERVAL_SECONDS * (atStep - 1L);
      }
      long base;
      if (wrap) {
        base =
            between(key + "|high", 1, 200) * TWO_32 + (TWO_32 - perSecond * INTERVAL_SECONDS / 2);
      } else {
        base = between(key + "|base", 1_000_000L, 4_000_000_000_000L);
      }
      return base + perSecond * INTERVAL_SECONDS * (long) atStep;
    }

    private void ifCol(int column, int index, SnmpValue v) {
      out.put(IF_ENTRY.append(column, index), v);
    }

    private void ifxCol(int column, int index, SnmpValue v) {
      out.put(IFX_ENTRY.append(column, index), v);
    }

    private byte[] mac(int kind, int n) {
      SplittableRandom r = random("mac|" + kind);
      return new byte[] {
        0x02, 0x00, (byte) kind, (byte) r.nextInt(256), (byte) r.nextInt(256), (byte) n
      };
    }

    /** A documentation address (RFC 5737) unique to the profile. */
    private int[] managementAddress() {
      int host = (int) between("address", 10, 250);
      return new int[] {192, 0, 2, host};
    }

    private void addresses() {
      List<Port> ports = ports();
      int[] mgmt = managementAddress();
      Port first = ports.get(0);
      Port loopback = ports.get(ports.size() - 1);
      address(mgmt, ifIndex(first), new int[] {255, 255, 255, 0});
      address(new int[] {127, 0, 0, 1}, ifIndex(loopback), new int[] {255, 0, 0, 0});
    }

    private void address(int[] a, int ifIndex, int[] mask) {
      Oid entry = Oid.parse("1.3.6.1.2.1.4.20.1");
      out.put(entry.append(1).append(a), SnmpValue.ipAddress(bytes(a)));
      out.put(entry.append(2).append(a), SnmpValue.integer(ifIndex));
      out.put(entry.append(3).append(a), SnmpValue.ipAddress(bytes(mask)));
      out.put(entry.append(4).append(a), SnmpValue.integer(1));
      // ipAddressTable (RFC 4293): index ipv4(1), length 4, address.
      Oid row = Oid.of(1, 4).append(a);
      Oid entry2 = Oid.parse("1.3.6.1.2.1.4.34.1");
      out.put(entry2.append(3).append(row), SnmpValue.integer(ifIndex));
      out.put(entry2.append(4).append(row), SnmpValue.integer(1));
    }

    private static byte[] bytes(int[] a) {
      byte[] b = new byte[a.length];
      for (int i = 0; i < a.length; i++) {
        b[i] = (byte) a[i];
      }
      return b;
    }

    private void lldp() {
      List<Port> ports = ports();
      put("1.0.8802.1.1.2.1.3.1.0", SnmpValue.integer(4));
      put("1.0.8802.1.1.2.1.3.2.0", SnmpValue.octets(mac(0x30, 0)));
      put("1.0.8802.1.1.2.1.3.3.0", SnmpValue.text(template.sysName()));
      Oid loc = Oid.parse("1.0.8802.1.1.2.1.3.7.1");
      for (Port p : ports) {
        if (p.type() == 24) {
          continue;
        }
        out.put(loc.append(2, p.number()), SnmpValue.integer(5));
        out.put(loc.append(3, p.number()), SnmpValue.text(p.name()));
        out.put(loc.append(4, p.number()), SnmpValue.text(p.name()));
      }
      Oid rem = Oid.parse("1.0.8802.1.1.2.1.4.1.1");
      Oid man = Oid.parse("1.0.8802.1.1.2.1.4.2.1");
      int neighbors = Math.min(2, template.ports());
      for (int n = 1; n <= neighbors; n++) {
        Oid index = Oid.of(0, n, 1);
        out.put(rem.append(4).append(index), SnmpValue.integer(4));
        out.put(rem.append(5).append(index), SnmpValue.octets(mac(0x20, n)));
        out.put(rem.append(6).append(index), SnmpValue.integer(5));
        out.put(rem.append(7).append(index), SnmpValue.text("Ethernet" + (48 + n)));
        out.put(rem.append(8).append(index), SnmpValue.text("to " + template.sysName()));
        out.put(rem.append(9).append(index), SnmpValue.text("synth-core-0" + n + ".example.net"));
        out.put(rem.append(10).append(index), SnmpValue.text("Synthetic core switch"));
        out.put(rem.append(11).append(index), SnmpValue.octets(new byte[] {0x28, 0x00}));
        out.put(rem.append(12).append(index), SnmpValue.octets(new byte[] {0x28, 0x00}));
        Oid manIndex = index.append(1, 4, 192, 0, 2, 200 + n);
        out.put(man.append(3).append(manIndex), SnmpValue.integer(2));
        out.put(man.append(4).append(manIndex), SnmpValue.integer(0));
      }
    }

    private void cdp() {
      Port first = ports().get(0);
      Oid entry = Oid.parse("1.3.6.1.4.1.9.9.23.1.2.1.1");
      Oid index = Oid.of(ifIndex(first), 1);
      out.put(entry.append(3).append(index), SnmpValue.integer(1));
      out.put(
          entry.append(4).append(index),
          SnmpValue.octets(new byte[] {(byte) 192, 0, 2, (byte) 201}));
      out.put(entry.append(5).append(index), SnmpValue.text("Synthetic core software 1.0"));
      out.put(entry.append(6).append(index), SnmpValue.text("synth-core-01.example.net"));
      out.put(entry.append(7).append(index), SnmpValue.text("TenGigabitEthernet1/1/1"));
      out.put(entry.append(8).append(index), SnmpValue.text("synthetic platform"));
      out.put(entry.append(9).append(index), SnmpValue.octets(new byte[] {0, 0, 0, 0x28}));
      out.put(entry.append(11).append(index), SnmpValue.integer(1));
      out.put(entry.append(12).append(index), SnmpValue.integer(3));
    }

    // --- physical entities ---

    private record Entity(int index, int clazz, String name, int containedIn) {}

    private void baseEntities() {
      entities.put(1, new Entity(1, 3, "Chassis", 0));
      allocEntity(6);
      allocEntity(6);
      allocEntity(7);
      allocEntity(7);
      allocEntity(9);
    }

    private int allocEntity(int clazz) {
      if (!entities.containsKey(1)) {
        entities.put(1, new Entity(1, 3, "Chassis", 0));
      }
      int index = nextEntity++;
      int n = perClass.merge(clazz, 1, Integer::sum);
      entities.put(index, new Entity(index, clazz, entityKind(clazz) + " " + n, 1));
      return index;
    }

    private static String entityKind(int clazz) {
      return switch (clazz) {
        case 6 -> "Power Supply";
        case 7 -> "Fan";
        case 8 -> "Sensor";
        case 9 -> "Module";
        case 12 -> "CPU";
        default -> "Component";
      };
    }

    private void entityTable() {
      SplittableRandom serials = random("serials");
      for (Entity e : entities.values()) {
        boolean chassis = e.clazz() == 3;
        String serial =
            chassis
                ? chassisSerial()
                : "SYN" + String.format(Locale.ROOT, "%09d", serials.nextInt(1_000_000_000));
        entCol(2, e, SnmpValue.text(chassis ? template.chassisModel() + " chassis" : e.name()));
        entCol(3, e, SnmpValue.oid(Oid.of(0, 0)));
        entCol(4, e, SnmpValue.integer(e.containedIn()));
        entCol(5, e, SnmpValue.integer(e.clazz()));
        entCol(6, e, SnmpValue.integer(chassis ? -1 : e.index()));
        entCol(7, e, SnmpValue.text(e.name()));
        entCol(8, e, SnmpValue.text("V01"));
        entCol(9, e, SnmpValue.text(chassis ? "1.0.0" : ""));
        entCol(10, e, SnmpValue.text(chassis ? "1.0.0" : ""));
        entCol(11, e, SnmpValue.text(serial));
        entCol(12, e, SnmpValue.text(template.vendorName()));
        entCol(
            13,
            e,
            SnmpValue.text(
                chassis
                    ? template.chassisModel()
                    : "SYN-" + e.name().replace(' ', '-').toUpperCase(Locale.ROOT)));
        boolean fru = e.clazz() == 6 || e.clazz() == 7 || e.clazz() == 9;
        entCol(16, e, SnmpValue.integer(fru ? 1 : 2));
      }
      put("1.3.6.1.2.1.47.1.4.1.0", SnmpValue.timeTicks(Math.min(uptimeTicks(), 4_500)));
    }

    private String chassisSerial() {
      return "SYN" + String.format(Locale.ROOT, "%09d", between("chassis-serial", 0, 999_999_999));
    }

    private void entCol(int column, Entity e, SnmpValue v) {
      out.put(ENT_PHYSICAL_ENTRY.append(column, e.index()), v);
    }

    // --- profile metrics ---

    private static final MetricDef.Filter NONE =
        new MetricDef.Filter(Oid.of(0, 0), List.of(), false);

    private void profileMetrics() {
      Map<Oid, List<MetricDef>> byTable = new LinkedHashMap<>();
      List<MetricDef> scalars = new ArrayList<>();
      for (MetricDef m : profile.metrics()) {
        if (m.isTable()) {
          byTable.computeIfAbsent(m.table(), k -> new ArrayList<>()).add(m);
        } else {
          scalars.add(m);
        }
      }
      byTable.forEach(this::table);
      for (MetricDef m : scalars) {
        Oid oid = m.scalar();
        if (oid != null && !out.containsKey(oid)) {
          out.put(oid, value(m, oid, 0, m.name()));
        }
      }
    }

    private void table(Oid table, List<MetricDef> defs) {
      boolean scalarGroup =
          defs.stream().anyMatch(m -> m.column() != null && m.column().size() == table.size() + 1);
      boolean entityIndexed = !scalarGroup && entityIndexed(table, defs);
      Map<MetricDef.Filter, List<MetricDef>> groups = new LinkedHashMap<>();
      List<MetricDef> common = new ArrayList<>();
      for (MetricDef m : defs) {
        MetricDef.Filter f = m.filter();
        if (scalarGroup || f == null || f.negate()) {
          common.add(m);
        } else {
          groups.computeIfAbsent(f, k -> new ArrayList<>()).add(m);
        }
      }
      if (groups.isEmpty()) {
        groups.put(NONE, List.of());
      }
      int rows = scalarGroup ? 1 : ROWS.getOrDefault(table.toString(), 2);
      int rowNo = 0;
      for (Map.Entry<MetricDef.Filter, List<MetricDef>> g : groups.entrySet()) {
        MetricDef.Filter filter = g.getKey();
        for (int r = 0; r < rows; r++) {
          Integer clazz = groupClass(filter);
          Oid index =
              scalarGroup
                  ? Oid.of(0)
                  : rowIndex(
                      table, rowNo, entityIndexed, clazz != null ? clazz : defaultClass(defs));
          Map<Oid, SnmpValue> row = new LinkedHashMap<>();
          if (!filter.equals(NONE)) {
            List<String> accepted = filter.accepted();
            row.put(filter.column(), typed(filter.column(), accepted.get(r % accepted.size())));
          }
          List<MetricDef> rowDefs = new ArrayList<>(g.getValue());
          rowDefs.addAll(common);
          for (MetricDef m : rowDefs) {
            relations(m, rowDefs, row, index);
          }
          for (MetricDef m : rowDefs) {
            fill(m, table, row, index, rowNo);
          }
          for (MetricDef m : rowDefs) {
            satisfyNegated(m, row);
          }
          for (Map.Entry<Oid, SnmpValue> cell : row.entrySet()) {
            out.put(cell.getKey().append(index), cell.getValue());
          }
          rowNo++;
        }
      }
    }

    private static boolean entityIndexed(Oid table, List<MetricDef> defs) {
      if (table.equals(ENTITY_SENSOR_TABLE)) {
        return true;
      }
      for (MetricDef m : defs) {
        if (m.transform() == MetricDef.Transform.ENTITY_SENSOR) {
          return true;
        }
        if (m.filter() != null && m.filter().column().startsWith(ENT_PHYSICAL_ENTRY)) {
          return true;
        }
        for (LabelDef l : m.labels().values()) {
          if (l.lookupColumn() != null
              && l.lookupIndexFrom() == null
              && l.lookupColumn().startsWith(ENT_PHYSICAL_ENTRY)) {
            return true;
          }
        }
      }
      return false;
    }

    private static @Nullable Integer groupClass(MetricDef.Filter f) {
      if (f.column().equals(ENT_PHYSICAL_CLASS) && !f.negate() && !f.accepted().isEmpty()) {
        return Integer.valueOf(f.accepted().get(0));
      }
      return null;
    }

    private static int defaultClass(List<MetricDef> defs) {
      for (MetricDef m : defs) {
        for (String key : m.labels().keySet()) {
          Integer c = classOfLabel(key);
          if (c != null) {
            return c;
          }
        }
      }
      return 8;
    }

    private static @Nullable Integer classOfLabel(String key) {
      return switch (key) {
        case "sensor" -> 8;
        case "fan" -> 7;
        case "psu" -> 6;
        case "module", "pool" -> 9;
        case "cpu" -> 12;
        default -> null;
      };
    }

    private Oid rowIndex(Oid table, int rowNo, boolean entityIndexed, int clazz) {
      IntFunction<Oid> hint = INDEXES.get(table.toString());
      if (hint != null) {
        return hint.apply(rowNo);
      }
      if (entityIndexed) {
        return Oid.of(allocEntity(clazz));
      }
      return Oid.of(rowNo + 1);
    }

    /** Index shapes of tables whose rows are not numbered 1, 2, ... */
    private static final Map<String, IntFunction<Oid>> INDEXES =
        Map.ofEntries(
            Map.entry("1.3.6.1.2.1.15.3", n -> Oid.of(198, 51, 100, n + 1)),
            Map.entry(
                "1.3.6.1.4.1.3375.2.2.10.13.2",
                n -> text(n == 0 ? "/Common/vs_web" : "/Common/vs_api")),
            Map.entry(
                "1.3.6.1.4.1.2636.3.1.13", n -> n == 0 ? Oid.of(9, 1, 0, 0) : Oid.of(7, 1, 0, 0)),
            Map.entry("1.3.6.1.2.1.43.11.1", n -> Oid.of(1, n + 1)),
            Map.entry("1.3.6.1.2.1.43.10.2", n -> Oid.of(1, n + 1)),
            Map.entry("1.3.6.1.4.1.9.9.147.1.2.1.1", n -> Oid.of(6 + n)),
            Map.entry(
                "1.3.6.1.4.1.47196.4.1.1.3.22.1.0.1",
                n -> text("management_module").append(text("1/" + (n + 1)))),
            Map.entry(
                "1.3.6.1.4.1.47196.4.1.1.3.11.2.1", n -> text("1").append(text("1/" + (n + 1)))),
            Map.entry(
                "1.3.6.1.4.1.47196.4.1.1.3.11.5.1", n -> text("1").append(text("1/" + (n + 1)))),
            Map.entry(
                "1.3.6.1.4.1.47196.4.1.1.3.11.3.1",
                n -> text("1").append(text("1/1-sensor-" + (n + 1)))));

    /** A length-prefixed string index. */
    private static Oid text(String s) {
      byte[] b = s.getBytes(StandardCharsets.US_ASCII);
      int[] parts = new int[b.length + 1];
      parts[0] = b.length;
      for (int i = 0; i < b.length; i++) {
        parts[i + 1] = b[i];
      }
      return Oid.of(parts);
    }

    /** Columns tied by percent_of or difference, generated together so that they agree. */
    private void relations(
        MetricDef m, List<MetricDef> rowDefs, Map<Oid, SnmpValue> row, Oid index) {
      MetricDef.PercentOf p = m.percentOf();
      String key = m.table() + "|" + index;
      if (p != null) {
        long total =
            amount(
                bytesDef(rowDefs, p.total(), p.used(), p.free(), m),
                key + "|" + p.total() + p.used() + p.free());
        long used = total * between(key + "|share", 20, 70) / 100;
        if (p.total() != null) {
          row.putIfAbsent(p.total(), number(p.total(), total));
        }
        if (p.used() != null) {
          row.putIfAbsent(p.used(), number(p.used(), used));
        }
        if (p.free() != null) {
          row.putIfAbsent(p.free(), number(p.free(), total - used));
        }
      }
      MetricDef.Difference d = m.difference();
      if (d != null) {
        long a =
            amount(
                bytesDef(rowDefs, d.minuend(), d.subtrahend(), null, m), key + "|" + d.minuend());
        row.putIfAbsent(d.minuend(), number(d.minuend(), a));
        row.putIfAbsent(
            d.subtrahend(), number(d.subtrahend(), a * between(key + "|part", 20, 70) / 100));
      }
    }

    /**
     * The definition that gives the amounts of related columns a unit: one in bytes that reads one
     * of them (its scale applies), else {@code fallback}.
     */
    private static MetricDef bytesDef(
        List<MetricDef> rowDefs,
        @Nullable Oid a,
        @Nullable Oid b,
        @Nullable Oid c,
        MetricDef fallback) {
      for (MetricDef d : rowDefs) {
        Oid col = d.column();
        if ("bytes".equals(d.unit())
            && col != null
            && (col.equals(a) || col.equals(b) || col.equals(c))) {
          return d;
        }
      }
      return fallback;
    }

    /** A raw amount for relations: bytes divided by the scale, or a plain count. */
    private long amount(MetricDef m, String key) {
      if ("bytes".equals(m.unit())) {
        long bytes = between(key, 2L << 30, 16L << 30);
        double scale = m.scale() == 0 ? 1 : m.scale();
        long scaleColumn = m.scaleColumn() != null ? 4_096 : 1;
        return Math.max(1, Math.round(bytes / scale / scaleColumn));
      }
      if ("percent".equals(m.unit())
          && m.table() != null
          && m.table().toString().startsWith("1.3.6.1.2.1.43")) {
        return 100;
      }
      return between(key, 10_000, 100_000_000);
    }

    private void fill(MetricDef m, Oid table, Map<Oid, SnmpValue> row, Oid index, int rowNo) {
      Oid column = m.column();
      if (column != null && !row.containsKey(column)) {
        row.put(column, value(m, column, rowNo, m.name() + "|" + index));
      }
      if (m.transform() == MetricDef.Transform.ENTITY_SENSOR) {
        row.putIfAbsent(table.append(1, 2), SnmpValue.integer(9));
        row.putIfAbsent(table.append(1, 3), SnmpValue.integer(sensorPrecision(m)));
      }
      if (m.scaleColumn() != null) {
        row.putIfAbsent(m.scaleColumn(), SnmpValue.integer(4_096));
      }
      MetricDef.DownAfterUp d = m.downAfterUp();
      if (d != null && d.admin() != null) {
        row.putIfAbsent(d.admin().column(), typed(d.admin().column(), d.admin().accepted().get(0)));
      }
      for (Map.Entry<String, LabelDef> e : m.labels().entrySet()) {
        LabelDef l = e.getValue();
        if (l.column() != null) {
          row.putIfAbsent(l.column(), SnmpValue.text(labelText(l.column(), e.getKey(), rowNo)));
        }
        if (l.lookupColumn() != null) {
          Oid target = index;
          if (l.lookupIndexFrom() != null) {
            SnmpValue from = row.get(l.lookupIndexFrom());
            int ent;
            if (from == null) {
              Integer c = classOfLabel(e.getKey());
              ent = allocEntity(c != null ? c : 9);
              row.put(l.lookupIndexFrom(), SnmpValue.integer(ent));
            } else {
              ent = (int) from.longValue();
            }
            target = Oid.of(ent);
          }
          lookup(l.lookupColumn(), target, e.getKey());
        }
      }
    }

    private void lookup(Oid column, Oid target, String labelKey) {
      if (column.startsWith(ENT_PHYSICAL_ENTRY) && target.size() == 1) {
        int index = (int) target.get(0);
        if (!entities.containsKey(index)) {
          Integer c = classOfLabel(labelKey);
          entities.put(index, new Entity(index, c != null ? c : 9, "Component " + index, 1));
        }
        return;
      }
      out.putIfAbsent(column.append(target), SnmpValue.text(labelKey + " " + target));
    }

    private static int sensorPrecision(MetricDef m) {
      return "dbm".equals(m.unit()) || "volts".equals(m.unit()) ? 1 : 0;
    }

    private String labelText(Oid column, String labelKey, int rowNo) {
      List<String> texts = TEXTS.get(column.toString());
      if (texts != null) {
        return texts.get(rowNo % texts.size());
      }
      String title =
          labelKey.substring(0, 1).toUpperCase(Locale.ROOT)
              + labelKey.substring(1).replace('_', ' ');
      return title + " " + (rowNo + 1);
    }

    /** Makes a not_in filter pass on its own column. */
    private void satisfyNegated(MetricDef m, Map<Oid, SnmpValue> row) {
      MetricDef.Filter f = m.filter();
      if (f == null || !f.negate()) {
        return;
      }
      SnmpValue v = row.get(f.column());
      if (v == null) {
        row.put(f.column(), SnmpValue.integer(1));
        return;
      }
      if (v.isNumeric() && f.accepted().contains(Long.toString(v.longValue()))) {
        row.put(f.column(), SnmpValue.integer((int) v.longValue() + 1));
      }
    }

    /** The healthy raw value of a metric's value column (or scalar). */
    private SnmpValue value(MetricDef m, Oid oid, int rowNo, String key) {
      List<String> hint = VALUES.get(oid.toString());
      if (hint != null) {
        return typed(oid, hint.get(rowNo % hint.size()));
      }
      if (!m.statusMap().isEmpty()) {
        String ok = null;
        for (Map.Entry<String, String> e : new TreeMap<>(m.statusMap()).entrySet()) {
          if ("ok".equals(e.getValue())) {
            ok = e.getKey();
            break;
          }
        }
        return typed(oid, ok != null ? ok : m.statusMap().keySet().iterator().next());
      }
      if (!m.valueMap().isEmpty()) {
        String first = null;
        for (String k : new TreeMap<>(m.valueMap()).keySet()) {
          if (!"default".equals(k)) {
            first = k;
            break;
          }
        }
        return typed(oid, first != null ? first : "0");
      }
      MetricDef.DownAfterUp d = m.downAfterUp();
      if (d != null && !d.up().isEmpty()) {
        return typed(oid, d.up().get(0));
      }
      if (m.transform() == MetricDef.Transform.CHANGE_COUNT) {
        return typed(oid, "1");
      }
      if (m.kind() == MetricKind.COUNTER) {
        long perSecond = between(key + "|rate", 1, 20);
        return SnmpValue.counter32(counterAt(key, perSecond, false, step) % TWO_32);
      }
      double target = target(m, key);
      double raw = target;
      if (m.transform() == MetricDef.Transform.ENTITY_SENSOR) {
        raw = target * Math.pow(10, sensorPrecision(m));
      } else if (m.scale() != 0 && m.scale() != 1) {
        raw = (target - m.offset()) / m.scale();
      }
      return number(oid, Math.round(raw));
    }

    /** A plausible healthy value in the metric's unit. */
    private double target(MetricDef m, String key) {
      String unit = m.unit() == null ? "" : m.unit();
      return switch (unit) {
        case "percent" -> between(key, 5, 65);
        case "celsius" -> between(key, 30, 55);
        case "rpm" -> between(key, 3_000, 9_000);
        case "volts" -> between(key, 110, 130) / 10.0;
        case "amperes" -> between(key, 10, 80) / 10.0;
        case "watts" -> between(key, 80, 350);
        case "dbm" -> -between(key, 10, 40) / 10.0;
        case "bytes" -> between(key, 1L << 30, 8L << 30);
        case "seconds" -> between(key, 600, 864_000);
        default -> between(key, 1, 1_000);
      };
    }

    /** A number of the column's type: Gauge32, or Counter64 above 32 bits, Integer32 below 0. */
    private static SnmpValue number(Oid oid, long v) {
      SnmpValue.Type type = TYPES.get(oid.toString());
      if (type == SnmpValue.Type.TIMETICKS) {
        return SnmpValue.timeTicks(v);
      }
      if (type == SnmpValue.Type.INTEGER && v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
        return SnmpValue.integer((int) v);
      }
      if (v < 0) {
        return SnmpValue.integer((int) Math.max(Integer.MIN_VALUE, v));
      }
      return v > MAX_UNSIGNED_32 ? SnmpValue.counter64(v) : SnmpValue.gauge32(v);
    }

    /** A raw text as its natural type: an integer, an OID or a string. */
    private static SnmpValue typed(Oid oid, String text) {
      if (INTEGER.matcher(text).matches()) {
        SnmpValue.Type type = TYPES.get(oid.toString());
        long v = Long.parseLong(text);
        return type == SnmpValue.Type.GAUGE32 ? SnmpValue.gauge32(v) : SnmpValue.integer((int) v);
      }
      if (OID_TEXT.matcher(text).matches()) {
        return SnmpValue.oid(Oid.parse(text));
      }
      return SnmpValue.text(text);
    }

    // --- metadata ---

    private void metadata() {
      for (Map.Entry<String, MetadataDef> e : profile.metadata().entrySet()) {
        Oid oid = e.getValue().oid();
        if (oid == null || out.containsKey(oid)) {
          continue;
        }
        String text = METADATA.get(oid.toString());
        if (text == null) {
          text =
              switch (e.getKey()) {
                case "serial" -> chassisSerial();
                case "model" -> template.chassisModel();
                case "os_version" -> "1.0.0";
                default -> "Synthetic";
              };
        }
        out.put(oid, SnmpValue.text(text));
      }
    }

    private void put(String oid, SnmpValue v) {
      out.put(Oid.parse(oid), v);
    }
  }
}
