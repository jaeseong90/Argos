/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.profile.ProfileDefinition.Origin;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Profile loading and validation (docs/24 sections 4.1, 4.5; T-SV-316a~e, T-SV-320). */
@Tag("req:C-307")
class ProfileLoaderTest {

  static final String BASE =
      """
      profile: base
      version: 1
      metadata:
        os_version:
          oid: 1.3.6.1.2.1.1.1.0
          extract: 'Version (\\S+)'
      metrics:
        - name: snmp_cpu_utilization_percent
          source: "UCD-SNMP-MIB::ssCpuIdle"
          scalar: 1.3.6.1.4.1.2021.11.11.0
          kind: gauge
          unit: percent
          scale: -1
          offset: 100
      """;

  static ProfileCatalog.Input in(Origin o, String file, String text) {
    return new ProfileCatalog.Input(o, file, text);
  }

  @Test
  @DisplayName(
      "T-SV-316a schema: unknown keys, non-numeric OIDs, names, regex length and groups are errors"
          + " with a field path")
  void schema() {
    String bad =
        """
        profile: Bad_Name
        version: 1
        colour: red
        metrics:
          - name: cpu
            source: X::y
            scalar: iso.3.6
            kind: gauge
          - name: snmp_x
            source: X::z
            table: 1.3.6.1.2.1.2.2
            column: 1.3.6.1.2.1.31.1.1.1.1
            kind: counter
            labels:
              env:
                index: true
              name:
                column: 1.3.6.1.2.1.2.2.1.2
                extract: '%s'
        """
            .formatted("(" + "a".repeat(300) + ")");
    ProfileParser.Result r = ProfileParser.parse("bad.yaml", bad, Origin.BUILTIN);
    assertThat(r.definition()).isNull();
    assertThat(r.errors())
        .anyMatch(e -> e.startsWith("profile:"))
        .anyMatch(e -> e.startsWith("colour: unknown key"))
        .anyMatch(e -> e.startsWith("metrics[0].name:"))
        .anyMatch(e -> e.startsWith("metrics[0].scalar: not a numeric OID"))
        .anyMatch(e -> e.startsWith("metrics[1].column: must start with the table OID"))
        .anyMatch(e -> e.startsWith("metrics[1].labels.env: reserved tag key"))
        .anyMatch(e -> e.startsWith("metrics[1].labels.name.extract:"));
    ProfileParser.Result ok = ProfileParser.parse("base.yaml", BASE, Origin.BUILTIN);
    assertThat(ok.errors()).isEmpty();
    assertThat(ok.definition().metrics()).hasSize(1);
  }

  @Test
  @DisplayName("T-SV-316b extends: depth at most 4, cycles refused, a missing parent refused")
  void inheritance() {
    List<ProfileCatalog.Input> inputs = new ArrayList<>();
    inputs.add(in(Origin.BUILTIN, "base.yaml", BASE));
    String prev = "base";
    for (int i = 1; i <= 5; i++) {
      inputs.add(
          in(
              Origin.BUILTIN,
              "p" + i + ".yaml",
              "profile: p" + i + "\nversion: 1\nextends: [" + prev + "]\n"));
      prev = "p" + i;
    }
    inputs.add(in(Origin.BUILTIN, "c1.yaml", "profile: c1\nversion: 1\nextends: [c2]\n"));
    inputs.add(in(Origin.BUILTIN, "c2.yaml", "profile: c2\nversion: 1\nextends: [c1]\n"));
    inputs.add(
        in(Origin.BUILTIN, "orphan.yaml", "profile: orphan\nversion: 1\nextends: [nothing]\n"));
    for (int i = 1; i <= 7; i++) {
      inputs.add(in(Origin.BUILTIN, "w" + i + ".yaml", "profile: w" + i + "\nversion: 1\n"));
    }
    inputs.add(
        in(
            Origin.BUILTIN,
            "wide.yaml",
            "profile: wide\nversion: 1\nextends: [base, w1, w2, w3, w4, w5, w6, w7]\n"));
    ProfileCatalog c = ProfileCatalog.build(inputs);
    assertThat(c.get("wide")).as("8 parents are depth 1 (PROFILES B1)").isPresent();
    assertThat(c.get("p4")).isPresent();
    assertThat(c.get("p4").get().metrics()).hasSize(1);
    assertThat(c.get("p5")).as("deeper than 4").isEmpty();
    assertThat(c.get("c1")).isEmpty();
    assertThat(c.get("c2")).isEmpty();
    assertThat(c.get("orphan")).isEmpty();
    assertThat(c.problems())
        .extracting(ProfileCatalog.Problem::profile)
        .contains("p5", "c1", "orphan");
  }

  @Test
  @DisplayName(
      "T-SV-316c limits: a file over 1 MiB and more than 500 metric definitions are refused")
  void limits() {
    StringBuilder big = new StringBuilder("profile: big\nversion: 1\nmetrics:\n");
    for (int i = 0; i < 501; i++) {
      big.append("  - {name: snmp_m")
          .append(i)
          .append(", source: X::y, scalar: 1.3.6.1.4.1.1.")
          .append(i)
          .append(".0, kind: gauge}\n");
    }
    assertThat(ProfileParser.parse("big.yaml", big.toString(), Origin.USER).errors())
        .anyMatch(e -> e.contains("more than 500"));
    String huge = "profile: huge\nversion: 1\n#" + "x".repeat(ProfileParser.MAX_FILE_BYTES) + "\n";
    assertThat(ProfileParser.parse("huge.yaml", huge, Origin.USER).errors())
        .anyMatch(e -> e.contains("1 MiB"));
  }

  @Test
  @DisplayName("T-SV-316d a broken file is skipped with its errors; the others apply")
  void partial() {
    ProfileCatalog c =
        ProfileCatalog.build(
            List.of(
                in(Origin.BUILTIN, "base.yaml", BASE),
                in(Origin.USER, "broken.yaml", "profile: broken\nversion: [\n"),
                in(Origin.USER, "ok.yaml", "profile: ok\nversion: 2\nextends: [base]\n")));
    assertThat(c.get("ok")).isPresent();
    assertThat(c.problems())
        .singleElement()
        .extracting(ProfileCatalog.Problem::file)
        .isEqualTo("broken.yaml");
  }

  @Test
  @DisplayName("T-SV-316e a user profile replaces the built-in of the same name")
  void userOverrides() {
    ProfileCatalog c =
        ProfileCatalog.build(
            List.of(
                in(Origin.BUILTIN, "base.yaml", BASE),
                in(Origin.USER, "base.yaml", "profile: base\nversion: 9\n")));
    assertThat(c.get("base").get().version()).isEqualTo(9);
    assertThat(c.entries())
        .filteredOn(e -> e.profile().name().equals("base"))
        .singleElement()
        .extracting(ProfileCatalog.Entry::overridesBuiltin)
        .isEqualTo(true);
  }

  @Test
  @DisplayName(
      "T-SV-320a/b the vendor of a sysObjectID by its enterprise number; an unknown number has none")
  void vendors() {
    VendorTable t =
        VendorTable.parse(
            """
            vendors:
              - {pen: 9, key: cisco, name: Cisco}
              - {pen: 6296, key: dasan, name: DASAN Networks}
              - {pen: 9, key: dup, name: Dup}
            """);
    assertThat(t.vendorOf(Oid.parse("1.3.6.1.4.1.9.1.1208")).map(VendorTable.Vendor::key))
        .hasValue("cisco");
    assertThat(t.vendorOf(Oid.parse("1.3.6.1.4.1.6296.1.2")).map(VendorTable.Vendor::key))
        .hasValue("dasan");
    assertThat(t.vendorOf(Oid.parse("1.3.6.1.4.1.99999.1"))).isEmpty();
    assertThat(t.vendorOf(Oid.parse("1.3.6.1.2.1.1"))).isEmpty();
    assertThat(t.errors()).singleElement().asString().contains("duplicate pen");
  }
}
