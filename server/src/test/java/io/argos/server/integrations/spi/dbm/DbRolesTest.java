/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The replication role names of ADR-0011 C-323. */
@Tag("req:C-323")
class DbRolesTest {

  @Test
  @DisplayName(
      "T-SV-425 replication role names: primary, master and source read as primary; standby,"
          + " replica, secondary, slave and Oracle's PHYSICAL/LOGICAL/SNAPSHOT STANDBY as"
          + " replica; writer, reader and mixed stay; anything else (resolving, blank, null) is"
          + " no role")
  void normalize() {
    assertThat(DbRoles.normalize("primary")).isEqualTo("primary");
    assertThat(DbRoles.normalize("MASTER")).isEqualTo("primary");
    assertThat(DbRoles.normalize(" source ")).isEqualTo("primary");
    for (String r :
        new String[] {
          "standby",
          "replica",
          "Secondary",
          "slave",
          "physical_standby",
          "logical_standby",
          "snapshot_standby"
        }) {
      assertThat(DbRoles.normalize(r)).as(r).isEqualTo("replica");
    }
    assertThat(DbRoles.normalize("writer")).isEqualTo("writer");
    assertThat(DbRoles.normalize("reader")).isEqualTo("reader");
    assertThat(DbRoles.normalize("mixed")).isEqualTo("mixed");
    assertThat(DbRoles.normalize("resolving")).isNull();
    assertThat(DbRoles.normalize("")).isNull();
    assertThat(DbRoles.normalize(null)).isNull();
    assertThat(DbRoles.ROLES).containsExactly("primary", "replica", "writer", "reader", "mixed");
  }
}
