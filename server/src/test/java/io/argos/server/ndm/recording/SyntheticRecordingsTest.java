/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.profile.BuiltinProfileFiles;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.testing.snmp.Snmprec;
import io.argos.server.testing.snmp.recording.SyntheticRecordings;
import io.argos.server.testing.snmp.recording.SyntheticRecordings.Scenario;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The synthetic recording generator and the committed recordings (docs/24 section 16.1, T-SV-353):
 * deterministic output, the poller scenarios (counter increase, 32-bit wrap, restart, renumbering,
 * link down), the self-generated notice and the committed files of {@code test/ndm/recordings}
 * equal to the generator's output.
 */
class SyntheticRecordingsTest {

  private static final long TWO_32 = 1L << 32;
  private static final Oid SYS_UP_TIME = Oid.parse("1.3.6.1.2.1.1.3.0");
  private static final Oid ENGINE_BOOTS = Oid.parse("1.3.6.1.6.3.10.2.1.2.0");
  private static final Oid IF_ENTRY = Oid.parse("1.3.6.1.2.1.2.2.1");
  private static final Oid IFX_ENTRY = Oid.parse("1.3.6.1.2.1.31.1.1.1");
  private static final String PROFILE = "cisco-ios";

  private static ProfileCatalog catalog;
  private static SyntheticRecordings recordings;

  @BeforeAll
  static void load() {
    catalog = BuiltinProfileFiles.catalog();
    recordings = new SyntheticRecordings(catalog);
  }

  @Test
  @DisplayName(
      "T-SV-353a the same profile, seed, scenario and step give the same recording; another seed"
          + " gives other values")
  void sameSeedSameOutput() {
    for (String profile : BuiltinProfileFiles.all()) {
      String a = recordings.snmprec(profile, 11, Scenario.STEADY, 2);
      String b = new SyntheticRecordings(catalog).snmprec(profile, 11, Scenario.STEADY, 2);
      assertThat(a).as(profile).isEqualTo(b);
      assertThat(recordings.snmprec(profile, 12, Scenario.STEADY, 2)).as(profile).isNotEqualTo(a);
    }
  }

  @Test
  @DisplayName(
      "T-SV-353b steady: 64-bit and 32-bit interface counters grow by rate x 60 s, sysUpTime by"
          + " 6,000 ticks")
  void steadyCountersGrow() {
    SortedMap<Oid, SnmpValue> s0 = generate(Scenario.STEADY, 0);
    SortedMap<Oid, SnmpValue> s1 = generate(Scenario.STEADY, 1);

    long hc0 = s0.get(IFX_ENTRY.append(6, 1)).longValue();
    long hc1 = s1.get(IFX_ENTRY.append(6, 1)).longValue();
    assertThat(hc1 - hc0).isPositive().isEqualTo(hc1 - hc0 - (hc1 - hc0) % 60);
    long lo0 = s0.get(IF_ENTRY.append(10, 1)).longValue();
    long lo1 = s1.get(IF_ENTRY.append(10, 1)).longValue();
    assertThat(Math.floorMod(lo1 - lo0, TWO_32)).isEqualTo(hc1 - hc0);
    assertThat(lo0).isEqualTo(hc0 % TWO_32);
    assertThat(s1.get(SYS_UP_TIME).longValue() - s0.get(SYS_UP_TIME).longValue()).isEqualTo(6_000);
    assertThat(s1.get(ENGINE_BOOTS)).isEqualTo(s0.get(ENGINE_BOOTS));
  }

  @Test
  @DisplayName(
      "T-SV-353b counter32 wrap: ifInOctets of port 1 falls between step 0 and 1 while"
          + " ifHCInOctets grows by the same increase; other counters keep growing")
  void counter32Wraps() {
    SortedMap<Oid, SnmpValue> s0 = generate(Scenario.COUNTER32_WRAP, 0);
    SortedMap<Oid, SnmpValue> s1 = generate(Scenario.COUNTER32_WRAP, 1);

    long lo0 = s0.get(IF_ENTRY.append(10, 1)).longValue();
    long lo1 = s1.get(IF_ENTRY.append(10, 1)).longValue();
    long hc0 = s0.get(IFX_ENTRY.append(6, 1)).longValue();
    long hc1 = s1.get(IFX_ENTRY.append(6, 1)).longValue();
    assertThat(lo1).isLessThan(lo0);
    assertThat(lo1 + TWO_32 - lo0).isEqualTo(hc1 - hc0).isPositive();
    assertThat(s1.get(IF_ENTRY.append(16, 1)).longValue())
        .isLessThan(s0.get(IF_ENTRY.append(16, 1)).longValue());
    assertThat(s1.get(IFX_ENTRY.append(6, 2)).longValue())
        .isGreaterThan(s0.get(IFX_ENTRY.append(6, 2)).longValue());
  }

  @Test
  @DisplayName(
      "T-SV-353b reboot: sysUpTime falls, snmpEngineBoots grows by one, interface and profile"
          + " counters restart from small values")
  void rebootRestartsTheDevice() {
    SortedMap<Oid, SnmpValue> s0 = generate(Scenario.REBOOT, 0);
    SortedMap<Oid, SnmpValue> s1 = generate(Scenario.REBOOT, 1);
    SortedMap<Oid, SnmpValue> s2 = generate(Scenario.REBOOT, 2);

    assertThat(s1.get(SYS_UP_TIME).longValue()).isLessThan(s0.get(SYS_UP_TIME).longValue());
    assertThat(s1.get(ENGINE_BOOTS).longValue()).isEqualTo(s0.get(ENGINE_BOOTS).longValue() + 1);
    assertThat(s2.get(SYS_UP_TIME).longValue() - s1.get(SYS_UP_TIME).longValue()).isEqualTo(6_000);
    long hc0 = s0.get(IFX_ENTRY.append(6, 1)).longValue();
    long hc1 = s1.get(IFX_ENTRY.append(6, 1)).longValue();
    long hc2 = s2.get(IFX_ENTRY.append(6, 1)).longValue();
    assertThat(hc1).isLessThan(hc0);
    assertThat(hc2).isGreaterThan(hc1);
  }

  @Test
  @DisplayName(
      "T-SV-353b renumbering: from step 1 the same interface names have new ifIndex values and"
          + " ifTableLastChange moves; link down: port 2 goes oper down, its counters stop and"
          + " ifLastChange moves")
  void renumberingAndLinkDown() {
    SortedMap<Oid, SnmpValue> r0 = generate(Scenario.RENUMBER, 0);
    SortedMap<Oid, SnmpValue> r1 = generate(Scenario.RENUMBER, 1);
    Map<String, Long> names0 = names(r0);
    Map<String, Long> names1 = names(r1);
    assertThat(names1.keySet()).isEqualTo(names0.keySet()).isNotEmpty();
    for (Map.Entry<String, Long> e : names0.entrySet()) {
      assertThat(names1.get(e.getKey()))
          .as(e.getKey())
          .isEqualTo(e.getValue() + SyntheticRecordings.RENUMBER_OFFSET);
    }
    Oid tableLastChange = Oid.parse("1.3.6.1.2.1.31.1.5.0");
    assertThat(r1.get(tableLastChange)).isNotEqualTo(r0.get(tableLastChange));

    SortedMap<Oid, SnmpValue> d0 = generate(Scenario.LINK_DOWN, 0);
    SortedMap<Oid, SnmpValue> d1 = generate(Scenario.LINK_DOWN, 1);
    int port = SyntheticRecordings.SCENARIO_PORT_DOWN;
    assertThat(d0.get(IF_ENTRY.append(8, port)).longValue()).isEqualTo(1);
    assertThat(d1.get(IF_ENTRY.append(8, port)).longValue()).isEqualTo(2);
    assertThat(d1.get(IF_ENTRY.append(7, port)).longValue()).isEqualTo(1);
    assertThat(d1.get(IFX_ENTRY.append(6, port))).isEqualTo(d0.get(IFX_ENTRY.append(6, port)));
    assertThat(d1.get(IF_ENTRY.append(9, port))).isNotEqualTo(d0.get(IF_ENTRY.append(9, port)));
  }

  @Test
  @DisplayName(
      "T-SV-353c every recording opens with the SPDX Apache-2.0 header and the self-generated"
          + " notice; the recordings folder README says the same")
  void recordingsCarryTheSelfGeneratedNotice() {
    String text = recordings.snmprec(PROFILE, 1, Scenario.STEADY, 0);
    assertThat(text)
        .startsWith("# SPDX-License-Identifier: Apache-2.0\n")
        .contains("Self-generated")
        .contains("every value is invented");
    Path readme = recordingDir().resolve("README.md");
    assertThat(readme).exists();
    String r = BuiltinProfileFiles.read(readme);
    assertThat(r).contains("SPDX-License-Identifier: Apache-2.0").contains("self-generated");
    for (Path f : committed()) {
      assertThat(BuiltinProfileFiles.read(f))
          .as(f.getFileName().toString())
          .startsWith("# SPDX-License-Identifier: Apache-2.0\n")
          .contains("Self-generated");
    }
  }

  @Test
  @DisplayName(
      "T-SV-353d test/ndm/recordings holds one recording per built-in profile (seed 307, steady,"
          + " step 0) equal to the generator's output")
  void committedRecordingsAreUpToDate() throws IOException {
    Path out = BuiltinProfileFiles.repositoryRoot().resolve("server/build/ndm-recordings");
    List<String> stale = new ArrayList<>();
    TreeSet<String> expected = new TreeSet<>();
    for (String profile : BuiltinProfileFiles.all()) {
      String name = SyntheticRecordings.fileName(profile);
      expected.add(name);
      String generated =
          recordings.snmprec(profile, SyntheticRecordings.DEFAULT_SEED, Scenario.STEADY, 0);
      Path file = recordingDir().resolve(name);
      String current = Files.exists(file) ? BuiltinProfileFiles.read(file) : "";
      if (!generated.equals(current.replace("\r\n", "\n"))) {
        Files.createDirectories(out);
        Files.writeString(out.resolve(name), generated, StandardCharsets.UTF_8);
        stale.add(name);
      } else {
        // The committed file must also parse (the recording format of snmpsim and FakeSnmpAgent).
        assertThat(Snmprec.parse(current)).isNotEmpty();
      }
    }
    TreeSet<String> present = new TreeSet<>();
    for (Path f : committed()) {
      present.add(f.getFileName().toString());
    }
    assertThat(present).as("recordings without a built-in profile").isSubsetOf(expected);
    if (!stale.isEmpty()) {
      fail(
          "Recordings differ from the generator: "
              + stale
              + ". The generated files are in "
              + out
              + "; if the profile or generator change is intended, copy them to "
              + recordingDir());
    }
  }

  private static SortedMap<Oid, SnmpValue> generate(Scenario scenario, int step) {
    return recordings.generate(PROFILE, SyntheticRecordings.DEFAULT_SEED, scenario, step);
  }

  /** ifName to ifIndex. */
  private static Map<String, Long> names(SortedMap<Oid, SnmpValue> values) {
    Map<String, Long> out = new TreeMap<>();
    Oid column = IFX_ENTRY.append(1);
    for (Map.Entry<Oid, SnmpValue> e : values.entrySet()) {
      if (e.getKey().startsWith(column) && e.getKey().size() == column.size() + 1) {
        out.put(e.getValue().text(), e.getKey().last());
      }
    }
    return out;
  }

  private static Path recordingDir() {
    return BuiltinProfileFiles.repositoryRoot().resolve("test/ndm/recordings");
  }

  private static List<Path> committed() {
    try (Stream<Path> s = Files.list(recordingDir())) {
      return s.filter(p -> p.toString().endsWith(".snmprec")).sorted().toList();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
