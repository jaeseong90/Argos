/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.Oid;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Static checks of the built-in device profiles and the vendor table (docs/24 sections 4.1 to 4.3,
 * 6.6; ADR-0011 C-307 (3); T-SV-350).
 */
class BuiltinProfilesTest {

  /** Names of docs/24 section 6.6 (device metrics). */
  private static final Set<String> STANDARD_METRICS =
      Set.of(
          "snmp_cpu_utilization_percent",
          "snmp_memory_used_bytes",
          "snmp_memory_total_bytes",
          "snmp_memory_utilization_percent",
          "snmp_storage_used_bytes",
          "snmp_storage_total_bytes",
          "snmp_storage_utilization_percent",
          "snmp_temperature_celsius",
          "snmp_temperature_status",
          "snmp_fan_status",
          "snmp_fan_speed_rpm",
          "snmp_psu_status",
          "snmp_psu_power_watts",
          "snmp_module_status",
          "snmp_voltage_volts",
          "snmp_current_amperes",
          "snmp_power_watts",
          "snmp_optical_power_dbm",
          "snmp_humidity_percent",
          "snmp_bgp_peer_state",
          "snmp_bgp_peer_down",
          "snmp_ha_role",
          "snmp_ha_sync_ok",
          "snmp_ha_failovers",
          "snmp_firewall_sessions_active",
          "snmp_firewall_sessions_max",
          "snmp_lb_vs_available",
          "snmp_ups_on_battery",
          "snmp_ups_battery_percent",
          "snmp_ups_runtime_seconds",
          "snmp_ups_load_percent",
          "snmp_printer_supply_percent");

  /** Further metrics of standard MIBs (RFC 1628, 2790, 3805, 4273), docs/24 section 4.3. */
  private static final Set<String> STANDARD_MIB_EXTRAS =
      Set.of(
          "snmp_bgp_peer_established_seconds",
          "snmp_bgp_peer_updates_received",
          "snmp_bgp_peer_remote_as",
          "snmp_ups_output_source",
          "snmp_ups_battery_status",
          "snmp_ups_seconds_on_battery",
          "snmp_ups_alarms",
          "snmp_printer_pages",
          "snmp_printer_status",
          "snmp_printer_device_status",
          "snmp_host_processes");

  /** Vendor-specific metrics: {@code snmp_<vendor>_<name>} (docs/24 section 6.1). */
  private static final Pattern VENDOR_METRIC =
      Pattern.compile(
          "snmp_(cisco|juniper|arista|hpe|aruba|fortinet|paloalto|checkpoint|f5|dell|synology|apc"
              + "|dasan|netsnmp)_[a-z0-9_]+");

  /** Unit of a name suffix (docs/24 section 6.1). */
  private static final Map<String, String> SUFFIX_UNITS =
      Map.of(
          "_percent", "percent",
          "_bytes", "bytes",
          "_celsius", "celsius",
          "_seconds", "seconds",
          "_rpm", "rpm",
          "_watts", "watts",
          "_volts", "volts",
          "_amperes", "amperes",
          "_dbm", "dbm");

  /** Korean vendors that docs/24 section 4.2 names. */
  private static final Map<Long, String> KOREAN_VENDORS =
      Map.of(
          10188L, "piolink",
          11563L, "ahnlab",
          9560L, "secui",
          37288L, "axgate",
          36141L, "ubiquoss",
          6296L, "dasan",
          27837L, "handreamnet");

  @Test
  @DisplayName(
      "T-SV-350a every built-in profile file loads without error, one file per profile of"
          + " docs/24 4.3 (12 standard + 19 vendor), file name = profile name")
  void everyBuiltinProfileLoads() {
    ProfileCatalog catalog = BuiltinProfileFiles.catalog();

    assertThat(catalog.problems()).as("profile files with errors").isEmpty();
    List<String> names = new ArrayList<>();
    for (ProfileCatalog.Entry e : catalog.entries()) {
      names.add(e.profile().name());
      assertThat(e.overridesBuiltin()).isFalse();
      String file = e.profile().definition().file();
      assertThat(file).as(e.profile().name()).isEqualTo(e.profile().name() + ".yaml");
    }
    assertThat(names).containsExactlyInAnyOrderElementsOf(BuiltinProfileFiles.all());
    assertThat(BuiltinProfileFiles.profileFiles()).hasSize(31);
    assertThat(catalog.generic().name()).isEqualTo(ProfileCatalog.GENERIC);
    assertThat(catalog.generic().definition().file()).isEqualTo("generic.yaml");
  }

  @Test
  @DisplayName(
      "T-SV-350b no two built-in profiles tie for a sysObjectID pattern (docs/24 4.2 rule 5); every"
          + " vendor profile matches, names its vendor and device type; abstract standard profiles"
          + " do not match")
  void builtinProfilesNeverTie() {
    ProfileCatalog catalog = BuiltinProfileFiles.catalog();

    assertThat(catalog.builtinConflicts()).isEmpty();
    for (String name : BuiltinProfileFiles.VENDOR) {
      ResolvedProfile p = catalog.get(name).orElseThrow();
      assertThat(p.definition().matchable()).as(name + " matches a sysObjectID").isTrue();
      if (!name.equals("printer")) {
        // printer covers many vendors: the enterprise number table names them.
        assertThat(p.vendor()).as(name + " vendor").isNotNull();
      }
      assertThat(p.type()).as(name + " device type").isNotNull();
      assertThat(p.chain()).as(name + " extends base").contains("base");
    }
    for (String name :
        List.of(
            "base",
            "if-mib",
            "ip-mib",
            "host-resources",
            "entity",
            "entity-sensor",
            "bgp4",
            "lldp",
            "cdp",
            "generic")) {
      assertThat(catalog.get(name).orElseThrow().definition().matchable())
          .as(name + " is abstract")
          .isFalse();
    }
    // A pattern of one built-in profile never equals a pattern of another with the same
    // sys_descr_contains rule (the catalog check), and no two profiles share a pattern at all.
    Map<OidPattern, String> owners = new HashMap<>();
    for (ProfileCatalog.Entry e : catalog.entries()) {
      for (OidPattern pattern : e.profile().definition().sysObjectIds()) {
        String previous = owners.put(pattern, e.profile().name());
        assertThat(previous).as("pattern " + pattern + " of " + e.profile().name()).isNull();
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-350c every metric names its MIB object in source (attribution only) and a public https"
          + " reference; names follow docs/24 6.1 and 6.6, units match the name suffix, status"
          + " metrics map to the normalized states")
  void everyMetricNamesItsSourceAndReference() {
    for (ProfileCatalog.Input in : BuiltinProfileFiles.inputs()) {
      ProfileParser.Result r =
          ProfileParser.parse(in.file(), in.text(), ProfileDefinition.Origin.BUILTIN);
      ProfileDefinition d = r.definition();
      assertThat(d).as(in.file() + " " + r.errors()).isNotNull();
      Set<String> keys = new TreeSet<>();
      for (MetricDef m : d.metrics()) {
        String where = d.name() + " " + m.name() + m.labels().keySet();
        assertThat(m.source()).as(where + " source").isNotBlank().contains("::");
        assertThat(m.ref()).as(where + " ref").isNotNull().startsWith("https://");
        assertThat(
                STANDARD_METRICS.contains(m.name())
                    || STANDARD_MIB_EXTRAS.contains(m.name())
                    || VENDOR_METRIC.matcher(m.name()).matches())
            .as(where + " is a docs/24 6.6 name, a standard MIB extra or snmp_<vendor>_<name>")
            .isTrue();
        for (Map.Entry<String, String> s : SUFFIX_UNITS.entrySet()) {
          if (m.name().endsWith(s.getKey())) {
            assertThat(m.unit()).as(where + " unit").isEqualTo(s.getValue());
          }
        }
        if (m.name().endsWith("_status")) {
          assertThat(m.statusMap()).as(where + " status_map").isNotEmpty();
          assertThat(m.statusMap().values()).as(where).contains("ok");
        } else {
          assertThat(m.statusMap()).as(where + " status_map only on _status").isEmpty();
        }
        if (m.kind() == io.argos.server.metricstore.api.MetricKind.COUNTER) {
          assertThat(m.name()).as(where).doesNotEndWith("_percent").doesNotEndWith("_status");
        }
        // A definition the same file repeats would silently replace the earlier one.
        assertThat(keys.add(m.overrideKey())).as(where + " repeated in the same file").isTrue();
        for (Oid column : m.columns()) {
          assertThat(column.size()).as(where).isGreaterThan(6);
        }
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-350c the vendor table (ndm/vendors.yaml) loads without error, covers every vendor"
          + " profile's enterprise number and the Korean vendors of docs/24 4.2")
  void vendorTableCoversProfilesAndKoreanVendors() {
    VendorTable table = VendorTable.parse(BuiltinProfileFiles.vendors());

    assertThat(table.errors()).isEmpty();
    assertThat(table.size()).isGreaterThanOrEqualTo(100);
    for (Map.Entry<Long, String> k : KOREAN_VENDORS.entrySet()) {
      assertThat(table.vendorOf(Oid.parse("1.3.6.1.4.1." + k.getKey() + ".1.1")))
          .as("PEN " + k.getKey())
          .get()
          .extracting(VendorTable.Vendor::key)
          .isEqualTo(k.getValue());
    }
    ProfileCatalog catalog = BuiltinProfileFiles.catalog();
    for (String name : BuiltinProfileFiles.VENDOR) {
      for (OidPattern pattern : catalog.get(name).orElseThrow().definition().sysObjectIds()) {
        Oid oid = pattern.oid();
        if (oid.startsWith(VendorTable.ENTERPRISES) && oid.size() > 7) {
          assertThat(table.vendorOf(oid.append(1)))
              .as(name + " " + pattern + " enterprise number in the vendor table")
              .isPresent();
        }
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-350a the profile directory holds only the built-in profile files (no stray YAML, no"
          + " MIB or recording files)")
  void profileDirectoryHoldsOnlyProfiles() {
    List<String> names = new ArrayList<>();
    for (Path f : BuiltinProfileFiles.profileFiles()) {
      names.add(f.getFileName().toString());
    }
    List<String> expected = new ArrayList<>();
    for (String n : BuiltinProfileFiles.all()) {
      expected.add(n + ".yaml");
    }
    assertThat(names).containsExactlyInAnyOrderElementsOf(expected);
  }
}
