/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.profile.BuiltinProfileFiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Static checks of the built-in trap definitions {@code ndm/traps/*.yaml} (docs/24 sections 8.5 and
 * 14; T-SV-354). The format is the one agreed with NDM-TRAP in the NDM contract notes. The files
 * are checked twice: strictly by this test's own reading (unknown keys are errors) and by the trap
 * engine's parser ({@link TrapCatalog#builtin()}), so a drift of either side fails here.
 */
class BuiltinTrapDefinitionsTest {

  private static final Set<String> TOP = Set.of("traps_version", "group", "traps");
  private static final Set<String> TRAP =
      Set.of("oid", "name", "mib", "ref", "severity", "description", "varbinds");
  private static final Set<String> VARBIND = Set.of("oid", "name", "sensitive");
  private static final Set<String> SEVERITIES = Set.of("info", "warning", "critical");
  private static final Pattern GROUP = Pattern.compile("[a-z0-9-]{1,64}");
  private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9-]{0,63}");
  private static final Pattern MIB = Pattern.compile("[A-Z][A-Za-z0-9-]{0,63}");

  /**
   * Varbinds that can carry personal data (docs/24 section 14): free text, user names, aliases,
   * contacts and locations. They must be {@code sensitive: true}.
   */
  private static final Pattern PERSONAL =
      Pattern.compile(
          "(?i).*(user|alias|contact|location|login|account|mail|phone|msgtext|message|objmsg"
              + "|argsstring).*");

  /** OIDs of personal-data objects wherever they appear as varbinds. */
  private static final Set<String> PERSONAL_OIDS =
      Set.of(
          "1.3.6.1.2.1.31.1.1.1.18", // ifAlias
          "1.3.6.1.2.1.1.4", // sysContact
          "1.3.6.1.2.1.1.6", // sysLocation
          "1.0.8802.1.1.2.1.4.1.1.8", // lldpRemPortDesc
          "1.3.6.1.4.1.9.9.41.1.2.3.1.5"); // clogHistMsgText

  /** Standard notifications docs/24 section 8.5 requires. */
  private static final Map<String, String> REQUIRED =
      Map.ofEntries(
          Map.entry("1.3.6.1.6.3.1.1.5.1", "coldStart"),
          Map.entry("1.3.6.1.6.3.1.1.5.2", "warmStart"),
          Map.entry("1.3.6.1.6.3.1.1.5.3", "linkDown"),
          Map.entry("1.3.6.1.6.3.1.1.5.4", "linkUp"),
          Map.entry("1.3.6.1.6.3.1.1.5.5", "authenticationFailure"),
          Map.entry("1.3.6.1.2.1.47.2.0.1", "entConfigChange"),
          Map.entry("1.3.6.1.2.1.15.0.1", "bgpEstablishedNotification"),
          Map.entry("1.3.6.1.2.1.15.0.2", "bgpBackwardTransNotification"),
          Map.entry("1.3.6.1.2.1.33.2.1", "upsTrapOnBattery"),
          Map.entry("1.3.6.1.2.1.33.2.3", "upsTrapAlarmEntryAdded"));

  private record Varbind(String oid, String name, boolean sensitive) {}

  private record Trap(
      String file, String oid, String name, String severity, List<Varbind> varbinds) {}

  @Test
  @DisplayName(
      "T-SV-354a every built-in trap definition file loads without error: known keys only, numeric"
          + " OIDs, MIB names as attribution, https reference, severity info|warning|critical;"
          + " the standard notifications of docs/24 8.5 are defined")
  void everyTrapDefinitionLoads() {
    List<Trap> traps = load();

    assertThat(traps).hasSizeGreaterThan(50);
    Map<String, String> byOid = new HashMap<>();
    for (Trap t : traps) {
      byOid.put(t.oid(), t.name());
    }
    for (Map.Entry<String, String> r : REQUIRED.entrySet()) {
      assertThat(byOid).as(r.getValue()).containsEntry(r.getKey(), r.getValue());
    }
    assertThat(BuiltinProfileFiles.trapFiles())
        .extracting(p -> p.getFileName().toString())
        .contains(
            "standard.yaml", "cisco.yaml", "juniper.yaml", "fortinet.yaml", "f5.yaml", "apc.yaml");
  }

  @Test
  @DisplayName(
      "T-SV-354a the trap engine's own parser (TrapCatalog.builtin) loads every built-in file"
          + " without error and holds each definition with its name, severity and varbind names")
  void trapEngineLoadsEveryDefinition() {
    TrapCatalog catalog = TrapCatalog.builtin();
    List<Trap> traps = load();

    assertThat(catalog.errors()).isEmpty();
    assertThat(catalog.size()).isEqualTo(traps.size());
    for (Trap t : traps) {
      TrapDefinition d = catalog.find(Oid.parse(t.oid()));
      assertThat(d).as(t.file() + " " + t.name()).isNotNull();
      assertThat(d.name()).isEqualTo(t.name());
      assertThat(d.severity().key()).as(t.name()).isEqualTo(t.severity());
      assertThat(d.group() + ".yaml").isEqualTo(t.file());
      for (Varbind v : t.varbinds()) {
        // A received varbind carries an instance suffix; the definition names it all the same.
        TrapDefinition.VarbindDefinition received = d.varbind(Oid.parse(v.oid()).append(7));
        assertThat(received).as(t.name() + " " + v.name()).isNotNull();
        assertThat(received.name()).isEqualTo(v.name());
        assertThat(received.sensitive()).as(t.name() + " " + v.name()).isEqualTo(v.sensitive());
      }
    }
  }

  @Test
  @DisplayName("T-SV-354b no trap OID is defined twice across the built-in files")
  void noDuplicateOid() {
    Map<String, String> seen = new HashMap<>();
    for (Trap t : load()) {
      String previous = seen.put(t.oid(), t.file() + " " + t.name());
      assertThat(previous).as(t.oid() + " in " + t.file()).isNull();
    }
  }

  @Test
  @DisplayName(
      "T-SV-354c varbinds that can carry personal data (aliases, user names, contacts, locations,"
          + " free message text) are sensitive; varbind OIDs are unique within a trap")
  void personalVarbindsAreSensitive() {
    for (Trap t : load()) {
      Set<String> oids = new java.util.HashSet<>();
      for (Varbind v : t.varbinds()) {
        String where = t.file() + " " + t.name() + " " + v.name();
        assertThat(oids.add(v.oid())).as(where + " repeated").isTrue();
        if (PERSONAL.matcher(v.name()).matches() || PERSONAL_OIDS.contains(v.oid())) {
          assertThat(v.sensitive()).as(where + " sensitive").isTrue();
        }
      }
    }
  }

  private static List<Trap> load() {
    List<Trap> out = new ArrayList<>();
    for (Path f : BuiltinProfileFiles.trapFiles()) {
      String file = f.getFileName().toString();
      Object root = yaml().load(BuiltinProfileFiles.read(f));
      assertThat(root).as(file).isInstanceOf(Map.class);
      Map<?, ?> top = (Map<?, ?>) root;
      assertThat(keys(top)).as(file + " keys").isSubsetOf(TOP);
      assertThat(top.get("traps_version")).as(file).isEqualTo(1);
      assertThat(top.get("group")).as(file).isEqualTo(file.substring(0, file.length() - 5));
      assertThat(GROUP.matcher(String.valueOf(top.get("group"))).matches()).isTrue();
      assertThat(top.get("traps")).as(file).isInstanceOf(List.class);
      List<?> traps = (List<?>) top.get("traps");
      assertThat(traps).as(file).isNotEmpty().hasSizeLessThanOrEqualTo(500);
      for (Object o : traps) {
        assertThat(o).as(file).isInstanceOf(Map.class);
        Map<?, ?> m = (Map<?, ?>) o;
        String name = String.valueOf(m.get("name"));
        String where = file + " " + name;
        assertThat(keys(m)).as(where + " keys").isSubsetOf(TRAP);
        assertThat(NAME.matcher(name).matches()).as(where + " name").isTrue();
        assertThat(MIB.matcher(String.valueOf(m.get("mib"))).matches()).as(where + " mib").isTrue();
        assertThat(String.valueOf(m.get("ref"))).as(where + " ref").startsWith("https://");
        assertThat(SEVERITIES).as(where + " severity").contains(String.valueOf(m.get("severity")));
        Object description = m.get("description");
        if (description != null) {
          assertThat(String.valueOf(description)).as(where).hasSizeBetween(1, 256);
        }
        String oid = String.valueOf(m.get("oid"));
        assertThat(Oid.isValid(oid)).as(where + " numeric OID").isTrue();
        List<Varbind> varbinds = new ArrayList<>();
        Object vbs = m.get("varbinds");
        if (vbs != null) {
          assertThat(vbs).as(where).isInstanceOf(List.class);
          assertThat((List<?>) vbs).as(where + " varbinds").hasSizeLessThanOrEqualTo(32);
          for (Object vo : (List<?>) vbs) {
            assertThat(vo).as(where).isInstanceOf(Map.class);
            Map<?, ?> v = (Map<?, ?>) vo;
            assertThat(keys(v)).as(where + " varbind keys").isSubsetOf(VARBIND);
            String voi = String.valueOf(v.get("oid"));
            String vname = String.valueOf(v.get("name"));
            assertThat(Oid.isValid(voi)).as(where + " varbind OID " + vname).isTrue();
            assertThat(NAME.matcher(vname).matches()).as(where + " varbind name").isTrue();
            Object sensitive = v.get("sensitive");
            assertThat(sensitive == null || sensitive instanceof Boolean).as(where).isTrue();
            varbinds.add(new Varbind(voi, vname, Boolean.TRUE.equals(sensitive)));
          }
        }
        out.add(new Trap(file, oid, name, String.valueOf(m.get("severity")), varbinds));
      }
    }
    return out;
  }

  private static Set<String> keys(Map<?, ?> m) {
    Set<String> out = new java.util.TreeSet<>();
    for (Object k : m.keySet()) {
      out.add(String.valueOf(k));
    }
    return out;
  }

  private static Yaml yaml() {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    options.setMaxAliasesForCollections(0);
    options.setAllowRecursiveKeys(false);
    options.setCodePointLimit(1 << 20);
    return new Yaml(new SafeConstructor(options));
  }
}
