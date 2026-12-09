/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.ndm.device.NdmDevice.InterfaceRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Interface selection and identity (docs/24 sections 5.3, 5.6; T-SV-312a~d). */
@Tag("req:C-307")
class InterfaceSelectionTest {

  private static InterfaceSelection.Candidate c(
      long idx, String name, String descr, int type, int admin, int oper, boolean everUp) {
    return new InterfaceSelection.Candidate(
        idx, name, descr, null, type, admin, oper, everUp, null, false);
  }

  @Test
  @DisplayName(
      "T-SV-312a defaults exclude software loopback, Null and lo, and never-up ports that are"
          + " administratively down")
  void defaults() {
    InterfaceRules none = InterfaceRules.DEFAULT;
    assertThat(InterfaceSelection.filterReason(c(1, "lo0", "lo0", 24, 1, 1, true), none))
        .isEqualTo("software_loopback");
    assertThat(InterfaceSelection.filterReason(c(2, "Null0", "Null0", 1, 1, 1, true), none))
        .isEqualTo("null_name");
    assertThat(InterfaceSelection.filterReason(c(3, "lo", "lo", 6, 1, 1, true), none))
        .isEqualTo("null_name");
    assertThat(InterfaceSelection.filterReason(c(4, "Gi1/0/4", "Gi", 6, 2, 2, false), none))
        .isEqualTo("never_up_admin_down");
    assertThat(InterfaceSelection.filterReason(c(5, "Gi1/0/5", "Gi", 6, 2, 2, true), none))
        .as("was up once")
        .isNull();
    assertThat(InterfaceSelection.filterReason(c(6, "Gi1/0/6", "Gi", 6, 1, 2, false), none))
        .as("admin up")
        .isNull();
  }

  @Test
  @DisplayName("T-SV-312b operator rules include and exclude; an override decides first")
  void rules() {
    InterfaceRules r =
        new InterfaceRules(List.of(6), List.of(), null, "^Gi1/0/4[0-8]$", null, null, true);
    assertThat(InterfaceSelection.filterReason(c(1, "Gi1/0/1", "d", 6, 1, 1, true), r)).isNull();
    assertThat(InterfaceSelection.filterReason(c(2, "Gi1/0/42", "d", 6, 1, 1, true), r))
        .isEqualTo("rule");
    assertThat(InterfaceSelection.filterReason(c(3, "Tu0", "d", 131, 1, 1, true), r))
        .isEqualTo("rule");
    InterfaceSelection.Candidate forced =
        new InterfaceSelection.Candidate(
            9, "lo9", "lo9", null, 24, 1, 1, true, Boolean.TRUE, false);
    assertThat(InterfaceSelection.filterReason(forced, r)).isNull();
    InterfaceSelection.Candidate off =
        new InterfaceSelection.Candidate(
            10, "Gi1/0/1", "d", null, 6, 1, 1, true, Boolean.FALSE, false);
    assertThat(InterfaceSelection.filterReason(off, InterfaceRules.DEFAULT)).isEqualTo("override");
  }

  @Test
  @DisplayName(
      "T-SV-312c identity basis: unique ifName, else unique ifDescr, else idx; a stored idx basis is"
          + " kept and a renumbered interface keeps its name basis")
  void bases() {
    List<InterfaceSelection.Candidate> all =
        List.of(
            c(1, "Gi1/0/1", "GigabitEthernet1/0/1", 6, 1, 1, true),
            c(2, "", "Vlan10", 136, 1, 1, true),
            c(3, "dup", "same", 6, 1, 1, true),
            c(4, "dup", "same", 6, 1, 1, true),
            c(5, "Gi1/0/5", "x", 6, 1, 1, true));
    Map<Long, String> b = InterfaceSelection.bases(all, Map.of(5L, "idx:5"));
    assertThat(b)
        .containsEntry(1L, "name:Gi1/0/1")
        .containsEntry(2L, "descr:Vlan10")
        .containsEntry(3L, "idx:3")
        .containsEntry(4L, "idx:4")
        .containsEntry(5L, "idx:5");
    // After a reboot Gi1/0/1 is ifIndex 101: the basis (and so the entity) is the same.
    Map<Long, String> after =
        InterfaceSelection.bases(
            List.of(c(101, "Gi1/0/1", "GigabitEthernet1/0/1", 6, 1, 1, true)), Map.of());
    assertThat(after).containsEntry(101L, "name:Gi1/0/1");
  }

  @Test
  @DisplayName(
      "T-SV-312d per-row GET below 25 % and 100 monitored, column walks otherwise; T-SV-304c the"
          + " cap keeps critical interfaces first")
  void readsAndCap() {
    assertThat(InterfaceSelection.perIndexReads(10, 400)).isTrue();
    assertThat(InterfaceSelection.perIndexReads(150, 1000)).isFalse();
    assertThat(InterfaceSelection.perIndexReads(30, 100)).isFalse();
    List<InterfaceSelection.Candidate> many = new ArrayList<>();
    for (int i = 1; i <= 5; i++) {
      many.add(
          new InterfaceSelection.Candidate(i, "p" + i, "p" + i, null, 6, 1, 1, true, null, i == 5));
    }
    assertThat(InterfaceSelection.overCap(many, 2)).containsExactly(2L, 3L, 4L);
  }
}
