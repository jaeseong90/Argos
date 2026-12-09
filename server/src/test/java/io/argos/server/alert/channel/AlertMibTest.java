/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-376 (C-317): {@code docs/snmp/ARGOS-ALERT-MIB.txt} and the constants of {@link SnmpTrapOids}
 * name the same object identifiers, the default base OID included. The MIB is read as text: every
 * {@code ::= { parent arc }} assignment is resolved from {@code enterprises}.
 */
@Tag("req:C-317")
class AlertMibTest {

  /**
   * A definition: the name and its macro on one line (so that {@code IMPORTS} followed by {@code
   * MODULE-IDENTITY} on the next line is not one), then the first {@code ::= { parent arcs }}.
   */
  private static final Pattern ASSIGNMENT =
      Pattern.compile(
          "(?m)^([a-zA-Z][A-Za-z0-9]*)[ \\t]+(?:OBJECT IDENTIFIER|MODULE-IDENTITY|"
              + "OBJECT-TYPE|NOTIFICATION-TYPE|OBJECT-GROUP|NOTIFICATION-GROUP|MODULE-COMPLIANCE)"
              + "[\\s\\S]*?::=\\s*\\{\\s*([a-zA-Z][A-Za-z0-9]*)\\s+([0-9 ]+?)\\s*\\}");

  private static Path mib() {
    Path p = Path.of("docs/snmp/ARGOS-ALERT-MIB.txt");
    for (int i = 0; i < 4 && !Files.exists(p); i++) {
      p = Path.of("..").resolve(p);
    }
    return p;
  }

  /** Name to dotted OID, resolved from {@code enterprises = 1.3.6.1.4.1}. */
  private static Map<String, String> oids() throws IOException {
    String text = Files.readString(mib(), StandardCharsets.UTF_8);
    Map<String, String[]> raw = new LinkedHashMap<>();
    Matcher m = ASSIGNMENT.matcher(text);
    while (m.find()) {
      raw.put(m.group(1), new String[] {m.group(2), m.group(3).trim().replaceAll("\\s+", ".")});
    }
    Map<String, String> resolved = new LinkedHashMap<>();
    resolved.put("enterprises", "1.3.6.1.4.1");
    boolean progress = true;
    while (progress) {
      progress = false;
      for (Map.Entry<String, String[]> e : raw.entrySet()) {
        if (!resolved.containsKey(e.getKey()) && resolved.containsKey(e.getValue()[0])) {
          resolved.put(e.getKey(), resolved.get(e.getValue()[0]) + "." + e.getValue()[1]);
          progress = true;
        }
      }
    }
    return resolved;
  }

  @Test
  @DisplayName("T-SV-376 the MIB's OIDs equal the code's: module = default base, objects, traps")
  void mibMatchesCode() throws IOException {
    Map<String, String> oids = oids();
    String base = SnmpTrapOids.DEFAULT_BASE_OID;
    assertThat(oids.get("argosAlertMIB")).isEqualTo(base);
    assertThat(oids.get("argosAlertFiring"))
        .isEqualTo(SnmpTrapOids.notification(base, SnmpTrapOids.FIRING));
    assertThat(oids.get("argosAlertResolved"))
        .isEqualTo(SnmpTrapOids.notification(base, SnmpTrapOids.RESOLVED));
    assertThat(oids.get("argosAlertTest"))
        .isEqualTo(SnmpTrapOids.notification(base, SnmpTrapOids.TEST));
    List<String> objectsInMib = new ArrayList<>();
    for (String name : oids.keySet()) {
      if (oids.get(name).startsWith(base + ".1.")) {
        objectsInMib.add(name);
      }
    }
    assertThat(objectsInMib).containsExactlyElementsOf(SnmpTrapOids.OBJECTS);
    for (String name : SnmpTrapOids.OBJECTS) {
      assertThat(oids.get(name))
          .as(name)
          .isEqualTo(SnmpTrapOids.object(base, SnmpTrapOids.arc(name)));
    }
    String text = Files.readString(mib(), StandardCharsets.UTF_8);
    assertThat(text)
        .contains(
            "INTEGER { warn("
                + SnmpTrapOids.SEVERITY_WARN
                + "), critical("
                + SnmpTrapOids.SEVERITY_CRITICAL
                + ") }")
        .contains(
            "INTEGER { firing("
                + SnmpTrapOids.STATE_FIRING
                + "), resolved("
                + SnmpTrapOids.STATE_RESOLVED
                + "), renotify("
                + SnmpTrapOids.STATE_RENOTIFY
                + ") }");
  }

  @Test
  @DisplayName("T-SV-376 base OIDs: enterprises or experimental, numeric, at most 32 arcs")
  void baseRules() {
    assertThat(SnmpTrapOids.validBase(SnmpTrapOids.DEFAULT_BASE_OID)).isTrue();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.3.77")).isTrue();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.2.1.1")).isFalse();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.4.1")).isFalse();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.4.1.32473.01")).isFalse();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.4.1.4294967296")).isFalse();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.4.1." + "1.".repeat(26) + "1")).isFalse();
    assertThat(SnmpTrapOids.validBase("1.3.6.1.4.1.x")).isFalse();
  }
}
