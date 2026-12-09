/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.testing.snmp.recording.MapSnmpSession;
import io.argos.server.testing.snmp.recording.SyntheticRecordings;
import io.argos.server.testing.snmp.recording.SyntheticRecordings.Scenario;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Profile conformance (docs/24 section 16.2, T-SV-352): every built-in profile evaluated by the
 * engine against its synthetic recording gives a value for every metric definition (no dead OID),
 * normalized healthy states, percentages within 0 to 100, every metadata field, and the profile
 * selection picks the profile for its own device.
 */
class ProfileConformanceTest {

  private static ProfileCatalog catalog;
  private static SyntheticRecordings recordings;

  @BeforeAll
  static void load() {
    catalog = BuiltinProfileFiles.catalog();
    recordings = new SyntheticRecordings(catalog);
  }

  static Stream<String> profiles() {
    return BuiltinProfileFiles.all().stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("profiles")
  @DisplayName(
      "T-SV-352 replaying the profile's synthetic recording, every metric definition yields a"
          + " value (no dead OID, no duplicate series), states are normalized and healthy,"
          + " percentages are 0..100, every metadata field has a value, selection picks the"
          + " profile")
  void everyMetricOfTheProfileHasAValue(String name) throws SnmpException {
    ResolvedProfile profile = catalog.get(name).orElseThrow();
    ProfileEvaluator.State state = new ProfileEvaluator.State();
    SortedMap<Oid, SnmpValue> first =
        recordings.generate(name, SyntheticRecordings.DEFAULT_SEED, Scenario.STEADY, 0);
    SortedMap<Oid, SnmpValue> second =
        recordings.generate(name, SyntheticRecordings.DEFAULT_SEED, Scenario.STEADY, 1);

    ProfileEvaluator.Output baseline = evaluate(profile, new MapSnmpSession(first), state);
    ProfileEvaluator.Output out = evaluate(profile, new MapSnmpSession(second), state);

    assertThat(baseline.duplicates()).as("duplicate series").isEmpty();
    assertThat(out.noSuchObject()).as("metrics without OIDs in the recording").isEmpty();
    assertThat(out.duplicates()).as("duplicate series").isEmpty();
    assertThat(out.truncated()).isFalse();
    for (MetricDef m : profile.metrics()) {
      List<ProfileEvaluator.SeriesValue> values =
          out.values().stream().filter(v -> produces(m, v)).toList();
      String where = name + " " + m.name() + m.labels().keySet() + " from " + m.origin();
      assertThat(values).as(where + " has a value").isNotEmpty();
      for (ProfileEvaluator.SeriesValue v : values) {
        assertThat(Double.isFinite(v.value())).as(where).isTrue();
        assertThat(v.labels().values())
            .as(where + " labels")
            .allSatisfy(l -> assertThat(l).isNotBlank());
        if (!m.statusMap().isEmpty()) {
          assertThat(v.value()).as(where + " healthy state").isEqualTo(0.0);
        }
        if ("percent".equals(m.unit())) {
          assertThat(v.value()).as(where + " percent").isBetween(0.0, 100.0);
        }
        if (m.kind() == MetricKind.COUNTER) {
          assertThat(v.value()).as(where + " counter increase").isGreaterThanOrEqualTo(0.0);
        }
      }
    }

    Map<String, String> metadata = ProfileEvaluator.metadata(profile, new MapSnmpSession(second));
    assertThat(metadata.keySet()).as(name + " metadata").containsAll(profile.metadata().keySet());

    if (profile.definition().matchable()) {
      ProfileCatalog.Selection s =
          catalog.select(
              null,
              second.get(Oid.parse("1.3.6.1.2.1.1.2.0")).oidValue(),
              second.get(Oid.parse("1.3.6.1.2.1.1.1.0")).text());
      assertThat(s.profile().name()).as(name + " selected for its own device").isEqualTo(name);
      assertThat(s.warning()).isNull();
    }
  }

  /** Whether {@code v} comes from definition {@code m}: same name, label keys and constants. */
  private static boolean produces(MetricDef m, ProfileEvaluator.SeriesValue v) {
    if (!m.name().equals(v.name()) || !m.labels().keySet().equals(v.labels().keySet())) {
      return false;
    }
    Map<String, String> constants = new TreeMap<>();
    m.labels()
        .forEach(
            (k, l) -> {
              if (l.value() != null) {
                constants.put(k, l.value());
              }
            });
    for (Map.Entry<String, String> c : constants.entrySet()) {
      if (!c.getValue().equals(v.labels().get(c.getKey()))) {
        return false;
      }
    }
    return true;
  }

  private static ProfileEvaluator.Output evaluate(
      ResolvedProfile profile, SnmpSession session, ProfileEvaluator.State state)
      throws SnmpException {
    return ProfileEvaluator.evaluate(
        profile, session, state, SnmpSession.DEFAULT_VARBIND_CAP, 0, () -> false);
  }
}
