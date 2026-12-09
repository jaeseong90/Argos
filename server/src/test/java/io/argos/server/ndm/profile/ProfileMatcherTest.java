/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.profile.ProfileDefinition.Origin;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Profile selection (docs/24 section 4.2; T-SV-317a~e). */
@Tag("req:C-307")
class ProfileMatcherTest {

  private static ProfileCatalog.Input p(Origin o, String name, String match) {
    return new ProfileCatalog.Input(
        o, name + ".yaml", "profile: " + name + "\nversion: 1\n" + match);
  }

  private static final ProfileCatalog CATALOG =
      ProfileCatalog.build(
          List.of(
              p(Origin.BUILTIN, "generic", ""),
              p(Origin.BUILTIN, "cisco", "match:\n  sys_object_id: ['1.3.6.1.4.1.9.*']\n"),
              p(Origin.BUILTIN, "cisco-ios", "match:\n  sys_object_id: ['1.3.6.1.4.1.9.1.*']\n"),
              p(
                  Origin.BUILTIN,
                  "cisco-nxos",
                  "match:\n  sys_object_id: ['1.3.6.1.4.1.9.1.*']\n  sys_descr_contains: [NX-OS]\n"),
              p(Origin.BUILTIN, "exact", "match:\n  sys_object_id: ['1.3.6.1.4.1.9.1.1208']\n"),
              p(Origin.USER, "mine", "match:\n  sys_object_id: ['1.3.6.1.4.1.9.1.*']\n"),
              p(Origin.USER, "aaa", "match:\n  sys_object_id: ['1.3.6.1.4.1.2636.*']\n"),
              p(Origin.USER, "bbb", "match:\n  sys_object_id: ['1.3.6.1.4.1.2636.*']\n")));

  @Test
  @DisplayName("T-SV-317a a pinned profile wins")
  void pinned() {
    assertThat(CATALOG.select("cisco", Oid.parse("1.3.6.1.4.1.9.1.1208"), null).profile().name())
        .isEqualTo("cisco");
  }

  @Test
  @DisplayName("T-SV-317b the longest fixed prefix wins (an exact OID over a prefix)")
  void longest() {
    assertThat(CATALOG.select(null, Oid.parse("1.3.6.1.4.1.9.1.1208"), "IOS").profile().name())
        .isEqualTo("exact");
    assertThat(CATALOG.select(null, Oid.parse("1.3.6.1.4.1.9.5.1"), "x").profile().name())
        .isEqualTo("cisco");
  }

  @Test
  @DisplayName(
      "T-SV-317c with the same prefix, the profile with a matching sys_descr_contains wins")
  void descr() {
    assertThat(
            CATALOG
                .select(null, Oid.parse("1.3.6.1.4.1.9.1.2000"), "Cisco NX-OS(tm) n9000")
                .profile()
                .name())
        .isEqualTo("cisco-nxos");
  }

  @Test
  @DisplayName(
      "T-SV-317d user over built-in; a tie between user profiles takes the first name with a warning")
  void user() {
    ProfileCatalog.Selection s = CATALOG.select(null, Oid.parse("1.3.6.1.4.1.9.1.2000"), "IOS");
    assertThat(s.profile().name()).isEqualTo("mine");
    ProfileCatalog.Selection tie = CATALOG.select(null, Oid.parse("1.3.6.1.4.1.2636.1.1"), null);
    assertThat(tie.profile().name()).isEqualTo("aaa");
    assertThat(tie.warning()).contains("aaa").contains("bbb");
  }

  @Test
  @DisplayName(
      "T-SV-317e no match and no sysObjectID fall back to generic; built-in ties are reported")
  void fallback() {
    assertThat(CATALOG.select(null, Oid.parse("1.3.6.1.4.1.8072.3.2.10"), null).reason())
        .isEqualTo("generic");
    assertThat(CATALOG.select(null, null, null).profile().name()).isEqualTo("generic");
    ProfileCatalog tie =
        ProfileCatalog.build(
            List.of(
                p(Origin.BUILTIN, "x", "match:\n  sys_object_id: ['1.2.3.*']\n"),
                p(Origin.BUILTIN, "y", "match:\n  sys_object_id: ['1.2.3.*']\n")));
    assertThat(tie.builtinConflicts()).singleElement().asString().startsWith("x|y|");
  }
}
