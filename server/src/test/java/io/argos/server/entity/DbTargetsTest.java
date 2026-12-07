/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.metricstore.api.MetricTags;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-110a, T-SV-110b (ADR-0011 C-295 (1)): the identity rules of database and host entities and
 * the tag rules of the catalog.
 */
@Tag("req:F-S05")
class DbTargetsTest {

  private static Optional<String> key(String text) {
    return DbTargets.parse(text, () -> "app01.example").map(DbTargets.Target::identityKey);
  }

  @Test
  @DisplayName(
      "T-SV-110a db_target texts of the agent give vendor://host:port identities: vendor aliases,"
          + " default ports, case, trailing dots, the logical database left out")
  void identities() {
    assertThat(key("postgresql://PG1.Example.:5432/shop"))
        .contains("postgresql://pg1.example:5432");
    assertThat(key("postgresql://pg1.example/shop")).contains("postgresql://pg1.example:5432");
    assertThat(key("postgresql://pg1.example:5432/other"))
        .contains("postgresql://pg1.example:5432");
    assertThat(key("mariadb://maria.example:3307/orders")).contains("mysql://maria.example:3307");
    assertThat(key("jdbc:mysql://db:3306/shop")).contains("mysql://db:3306");
    assertThat(key("sqlserver://ms2\\SQLEXPRESS:1433/inv"))
        .contains("sqlserver://ms2\\sqlexpress:1433");
    assertThat(key("postgresql://[2001:DB8::7]:5433/shop"))
        .contains("postgresql://[2001:db8::7]:5433");
    DbTargets.Target t = DbTargets.parse("postgresql://pg1:5432/shop", () -> null).orElseThrow();
    assertThat(t.vendor()).isEqualTo(Vendor.POSTGRESQL);
    assertThat(t.database()).isEqualTo("shop");
    assertThat(t.port()).isEqualTo(5432);
  }

  @Test
  @DisplayName(
      "T-SV-110a Oracle keeps the service name (upper case) in the identity; a TNS alias without"
          + " port and service gets the default port")
  void oracle() {
    assertThat(key("oracle://db1:1521/orclpdb1")).contains("oracle://db1:1521/ORCLPDB1");
    assertThat(key("oracle://db1:1521/")).contains("oracle://db1:1521");
    assertThat(key("oracle://tnsalias/")).contains("oracle://tnsalias:1521");
    assertThat(key("oracle://db1:1521/bad service")).contains("oracle://db1:1521");
  }

  @Test
  @DisplayName(
      "T-SV-110a a loopback host is the sending agent's machine; without a known machine the"
          + " text gives no entity (no shared 'localhost' database)")
  void loopback() {
    assertThat(key("postgresql://localhost:5432/shop")).contains("postgresql://app01.example:5432");
    assertThat(key("mysql://127.0.0.1:3306/shop")).contains("mysql://app01.example:3306");
    assertThat(key("mysql://[::1]:3306/shop")).contains("mysql://app01.example:3306");
    assertThat(DbTargets.parse("postgresql://localhost:5432/shop", () -> null)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-110a vendors outside the four, embedded databases, bad ports, credentials-like"
          + " characters and over-long texts give no entity")
  void refused() {
    assertThat(key("h2://h2srv:9093/shop")).isEmpty();
    assertThat(key("h2:mem:test")).isEmpty();
    assertThat(key("tibero://tb1:8629/tibero")).isEmpty();
    assertThat(key("unknown")).isEmpty();
    assertThat(key("postgresql://pg1:99999/shop")).isEmpty();
    assertThat(key("postgresql://pg1:0/shop")).isEmpty();
    assertThat(key("postgresql://pg1:54x2/shop")).isEmpty();
    assertThat(key("postgresql://user@pg1:5432/shop")).isEmpty();
    assertThat(key("postgresql://pg 1:5432/shop")).isEmpty();
    assertThat(key("postgresql://:5432/shop")).isEmpty();
    assertThat(key("postgresql://" + "h".repeat(256) + ":5432/x")).isEmpty();
    assertThat(key("postgresql://pg1:5432/" + "x".repeat(DbTargets.MAX_TEXT_CHARS))).isEmpty();
    assertThat(DbTargets.parse(null, () -> null)).isEmpty();
  }

  @Test
  @DisplayName("T-SV-110a a stored identity reads back as itself; anything else is not an identity")
  void ofIdentity() {
    assertThat(DbTargets.ofIdentity("oracle://db1:1521/ORCL")).isPresent();
    assertThat(DbTargets.ofIdentity("postgresql://pg1:5432")).isPresent();
    assertThat(DbTargets.ofIdentity("postgresql://pg1:5432/shop")).isEmpty();
    assertThat(DbTargets.ofIdentity("postgresql://PG1:5432")).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-110b host identities: lower case, no trailing dot, blank/unknown/odd characters give"
          + " none; loopback names")
  void hosts() {
    assertThat(HostNames.normalize(" App01.Example. ")).isEqualTo("app01.example");
    assertThat(HostNames.normalize("10.0.0.7")).isEqualTo("10.0.0.7");
    assertThat(HostNames.normalize("")).isNull();
    assertThat(HostNames.normalize("unknown")).isNull();
    assertThat(HostNames.normalize("bad host")).isNull();
    assertThat(HostNames.normalize("<script>")).isNull();
    assertThat(HostNames.normalize("h".repeat(256))).isNull();
    assertThat(HostNames.isLoopback("localhost")).isTrue();
    assertThat(HostNames.isLoopback("db.localhost")).isTrue();
    assertThat(HostNames.isLoopback("127.0.1.1")).isTrue();
    assertThat(HostNames.isLoopback("[::1]")).isTrue();
    assertThat(HostNames.isLoopback("db1")).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-110b producer tags: valid keys and values kept in key order up to 32, reserved keys"
          + " (computed) and invalid ones dropped and counted")
  void tags() {
    Map<String, String> in = new java.util.TreeMap<>();
    in.put("tier", "gold");
    in.put("team", "payments");
    in.put("Bad", "x");
    in.put("empty", "");
    in.put("ctl", "a\u0001b");
    for (String reserved : MetricTags.RESERVED) {
      in.put(reserved, "v");
    }
    for (int i = 0; i < 40; i++) {
      in.put("k" + (100 + i), "v" + i);
    }
    EntityTagRules.Cleaned c = EntityTagRules.clean(in);
    assertThat(c.tags()).hasSize(EntityTagRules.MAX_TAGS).containsEntry("k100", "v0");
    assertThat(c.tags()).doesNotContainKeys("team", "Bad", "empty", "ctl", "tier");
    assertThat(c.dropped())
        .containsEntry(EntityTagRules.Dropped.RESERVED, MetricTags.RESERVED.size())
        .containsEntry(EntityTagRules.Dropped.INVALID_KEY, 1)
        .containsEntry(EntityTagRules.Dropped.INVALID_VALUE, 2)
        .containsEntry(EntityTagRules.Dropped.TOO_MANY, 9);
    assertThat(EntityTagRules.validValue("x".repeat(128))).isTrue();
    assertThat(EntityTagRules.validValue("x".repeat(129))).isFalse();
  }
}
