/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository.TrapOverride;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T-SV-345a~d: the trap definition engine (docs/24 section 8.5): built-in definitions, the
 * operator's directory ({@code argos.ndm.trap-dir}, overriding built-ins), severity and ignore
 * overrides of PG V037, {@code sensitive} varbinds stored as {@code ****} and OIDs without a
 * definition kept numeric.
 */
@Tag("req:C-307")
@Tag("req:SEC-124")
class TrapDefinitionsTest {

  private static final Instant AT = Instant.parse("2026-12-08T10:00:00Z");
  private static final Oid LINK_DOWN = Oid.parse("1.3.6.1.6.3.1.1.5.3");
  private static final Oid COLD_START = Oid.parse("1.3.6.1.6.3.1.1.5.1");
  private static final Oid VENDOR = Oid.parse("1.3.6.1.4.1.99999.0.7");

  @TempDir Path dir;

  @Test
  @DisplayName("T-SV-345a built-in definitions: names, MIB, severity and varbind names")
  void builtin() {
    TrapDefinitions d = TrapTestKit.builtin();
    assertThat(d.errors()).isEmpty();
    assertThat(d.catalog().size()).isGreaterThan(20);
    TrapDefinitions.Resolved r = d.resolve(LINK_DOWN);
    assertThat(r.definition()).isNotNull();
    assertThat(r.definition().name()).isEqualTo("linkDown");
    assertThat(r.definition().mib()).isEqualTo("IF-MIB");
    assertThat(r.severity()).isEqualTo(TrapSeverity.WARNING);
    assertThat(r.ignored()).isFalse();
    assertThat(TrapCatalog.varbindName(r.definition(), Oid.parse("1.3.6.1.2.1.2.2.1.1.7")))
        .isEqualTo("ifIndex");
    assertThat(d.resolve(Oid.parse("1.3.6.1.6.3.1.1.5.4")).severity()).isEqualTo(TrapSeverity.INFO);
  }

  @Test
  @DisplayName(
      "T-SV-345b operator directory: own definitions, overriding a built-in, bad files skipped")
  void operatorDirectory() throws Exception {
    Files.writeString(
        dir.resolve("site.yaml"),
        """
        traps_version: 1
        group: site
        traps:
          - oid: 1.3.6.1.4.1.99999.0.7
            name: siteDoorOpen
            mib: SITE-MIB
            severity: critical
            varbinds:
              - { oid: 1.3.6.1.4.1.99999.1.1, name: doorName }
              - { oid: 1.3.6.1.4.1.99999.1.2, name: badgeHolder, sensitive: true }
          - oid: 1.3.6.1.6.3.1.1.5.3
            name: linkDown
            mib: IF-MIB
            severity: critical
        """,
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("broken.yaml"),
        "traps_version: 1\ngroup: broken\nunknown: 1\ntraps: []\n",
        StandardCharsets.UTF_8);
    TrapDefinitions d = new TrapDefinitions(dir, null);
    d.refresh();
    assertThat(d.catalog().operatorDefinitions()).isEqualTo(2);
    assertThat(d.resolve(VENDOR).definition().name()).isEqualTo("siteDoorOpen");
    assertThat(d.resolve(VENDOR).severity()).isEqualTo(TrapSeverity.CRITICAL);
    assertThat(d.resolve(LINK_DOWN).severity())
        .as("the operator's definition replaces the built-in one")
        .isEqualTo(TrapSeverity.CRITICAL);
    assertThat(d.errors()).anySatisfy(e -> assertThat(e).startsWith("broken.yaml"));
    // A changed file is read again on the next refresh.
    Files.writeString(
        dir.resolve("site.yaml"),
        "traps_version: 1\ngroup: site\ntraps: []\n",
        StandardCharsets.UTF_8);
    Files.setLastModifiedTime(
        dir.resolve("site.yaml"),
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000));
    d.refresh();
    assertThat(d.resolve(VENDOR).definition()).isNull();
    assertThat(d.resolve(LINK_DOWN).severity()).isEqualTo(TrapSeverity.WARNING);
  }

  @Test
  @DisplayName("T-SV-345c severity and ignore overrides (PG V037) win over the definition")
  void overrides() {
    NdmTrapOverrideRepository repo = mock(NdmTrapOverrideRepository.class);
    when(repo.list())
        .thenReturn(
            List.of(
                new TrapOverride(LINK_DOWN.toString(), "critical", false, null, AT),
                new TrapOverride(COLD_START.toString(), null, true, null, AT),
                new TrapOverride(VENDOR.toString(), "warning", false, null, AT)));
    TrapDefinitions d = new TrapDefinitions(null, repo);
    d.refresh();
    assertThat(d.resolve(LINK_DOWN).severity()).isEqualTo(TrapSeverity.CRITICAL);
    assertThat(d.resolve(LINK_DOWN).definition().name()).isEqualTo("linkDown");
    assertThat(d.resolve(COLD_START).ignored()).isTrue();
    assertThat(d.resolve(VENDOR).definition()).isNull();
    assertThat(d.resolve(VENDOR).severity()).isEqualTo(TrapSeverity.WARNING);

    // An ignored notification is neither stored nor counted in snmp_trap_count.
    TrapTestKit.Recorder rec = new TrapTestKit.Recorder();
    TrapProcessor p =
        TrapTestKit.processor(
            new TrapTestKit.Directory().add(TrapTestKit.device(5, "192.0.2.5", null)),
            null,
            d,
            rec,
            new TrapCounters(null),
            NdmPrivacy.Mode.MASKED,
            TrapTestKit.clock(AT));
    p.process(TrapTestKit.v2c(AT, "192.0.2.5", COLD_START.toString(), List.of()));
    p.tick(AT.plusSeconds(120));
    assertThat(rec.rows).isEmpty();
    assertThat(rec.points).isEmpty();
    assertThat(rec.events).as("an ignored coldStart links nothing").isEmpty();

    // Changed overrides are read again.
    when(repo.list()).thenReturn(List.of());
    d.reloadOverrides();
    assertThat(d.resolve(COLD_START).ignored()).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-345d sensitive varbinds are stored as ****, others masked; no definition: numeric OID")
  void sensitiveAndNumeric() throws Exception {
    Files.writeString(
        dir.resolve("site.yaml"),
        """
        traps_version: 1
        group: site
        traps:
          - oid: 1.3.6.1.4.1.99999.0.7
            name: siteDoorOpen
            mib: SITE-MIB
            severity: critical
            varbinds:
              - { oid: 1.3.6.1.4.1.99999.1.1, name: doorName }
              - { oid: 1.3.6.1.4.1.99999.1.2, name: badgeHolder, sensitive: true }
        """,
        StandardCharsets.UTF_8);
    TrapDefinitions d = new TrapDefinitions(dir, null);
    d.refresh();
    String secret = TrapTestKit.secret("holder-");
    TrapTestKit.Recorder rec = new TrapTestKit.Recorder();
    TrapProcessor p =
        TrapTestKit.processor(
            new TrapTestKit.Directory().add(TrapTestKit.device(5, "192.0.2.5", null)),
            null,
            d,
            rec,
            new TrapCounters(null),
            NdmPrivacy.Mode.MASKED,
            TrapTestKit.clock(AT));
    p.process(
        TrapTestKit.v2c(
            AT,
            "192.0.2.5",
            VENDOR.toString(),
            List.of(
                new VarBind(
                    Oid.parse("1.3.6.1.4.1.99999.1.1.0"), SnmpValue.text("door alice@example.com")),
                new VarBind(Oid.parse("1.3.6.1.4.1.99999.1.2.0"), SnmpValue.text(secret)),
                new VarBind(Oid.parse("1.3.6.1.4.1.99999.1.3.0"), SnmpValue.integer(42)))));
    // The built-in linkDown ifAlias is sensitive too.
    p.process(
        TrapTestKit.v2c(
            AT,
            "192.0.2.5",
            LINK_DOWN.toString(),
            List.of(
                new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.1.3"), SnmpValue.integer(3)),
                new VarBind(Oid.parse("1.3.6.1.2.1.31.1.1.1.18.3"), SnmpValue.text(secret)))));
    // No definition: the numeric OID, empty name and MIB, severity info.
    p.process(TrapTestKit.v2c(AT, "192.0.2.5", "1.3.6.1.4.1.99999.0.8", List.of()));
    assertThat(rec.rows).hasSize(3);
    TrapRecord door = rec.rows.get(0);
    assertThat(door.trapName()).isEqualTo("siteDoorOpen");
    assertThat(door.trapMib()).isEqualTo("SITE-MIB");
    assertThat(door.severity()).isEqualTo(TrapSeverity.CRITICAL);
    assertThat(door.varbinds())
        .extracting(TrapRecord.StoredVarbind::name, TrapRecord.StoredVarbind::value)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("doorName", "door <email>"),
            org.assertj.core.groups.Tuple.tuple("badgeHolder", "****"),
            org.assertj.core.groups.Tuple.tuple("", "42"));
    TrapRecord link = rec.rows.get(1);
    assertThat(link.varbinds())
        .extracting(TrapRecord.StoredVarbind::name, TrapRecord.StoredVarbind::value)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("ifIndex", "3"),
            org.assertj.core.groups.Tuple.tuple("ifAlias", "****"));
    TrapRecord bare = rec.rows.get(2);
    assertThat(bare.trapOid()).isEqualTo("1.3.6.1.4.1.99999.0.8");
    assertThat(bare.trapName()).isEmpty();
    assertThat(bare.trapMib()).isEmpty();
    assertThat(bare.severity()).isEqualTo(TrapSeverity.INFO);
    assertThat(rec.rows.toString()).doesNotContain(secret);

    // plain mode keeps non-sensitive text as is, sensitive stays ****.
    TrapTestKit.Recorder plain = new TrapTestKit.Recorder();
    TrapProcessor pp =
        TrapTestKit.processor(
            new TrapTestKit.Directory(),
            null,
            d,
            plain,
            new TrapCounters(null),
            NdmPrivacy.Mode.PLAIN,
            TrapTestKit.clock(AT));
    pp.process(
        TrapTestKit.v2c(
            AT,
            "192.0.2.5",
            VENDOR.toString(),
            List.of(
                new VarBind(
                    Oid.parse("1.3.6.1.4.1.99999.1.1.0"), SnmpValue.text("door alice@example.com")),
                new VarBind(Oid.parse("1.3.6.1.4.1.99999.1.2.0"), SnmpValue.text(secret)))));
    assertThat(plain.rows.get(0).varbinds())
        .extracting(TrapRecord.StoredVarbind::value)
        .containsExactly("door alice@example.com", "****");
  }
}
