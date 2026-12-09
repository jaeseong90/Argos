/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ops.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The idempotency and ALTER rules of 13 §13.2. */
@Tag("req:N-22")
class SchemaLintTest {

  @Test
  @DisplayName("T-ST-052 the bundled ClickHouse schema follows the runner rules")
  void bundledSchemaIsClean() {
    MigrationSource source = MigrationSource.fromClasspath(getClass().getClassLoader());
    SchemaTemplates templates = new SchemaTemplates(source);
    MigrationCatalog catalog = MigrationCatalog.load(source, templates);
    EnumColumns enums = new EnumColumns();
    for (SchemaScript script : catalog.scripts()) {
      assertThat(
              SchemaLint.violations(
                  SchemaTemplates.render(script.expanded(), SchemaParameters.defaults()), enums))
          .as(script.path())
          .isEmpty();
    }
    // V008 (C-310) appended 'JDBC_ISSUE' = 12 to the step type of V001, every number kept.
    assertThat(enums.column("argos.profile_step", "type").values())
        .containsEntry("SUMMARY", 11)
        .containsEntry("JDBC_ISSUE", 12)
        .hasSize(12);
  }

  @Test
  @DisplayName(
      "T-SV-379b an Enum8/Enum16 MODIFY COLUMN is allowed only when it keeps every earlier"
          + " 'name' = number pair and appends new ones (C-310, 13 §13.2)")
  void enumExtension() {
    EnumColumns enums = new EnumColumns();
    List<String> earlier =
        List.of(
            "CREATE TABLE IF NOT EXISTS argos.t (x Enum8('a' = 1, 'b' = 2), w Enum16('p' = 1000),"
                + " y UInt8) ENGINE = Memory",
            "ALTER TABLE argos.t ADD COLUMN IF NOT EXISTS z Enum8('it''s' = -1, 'n' = 0)");
    assertThat(SchemaLint.violations(earlier, enums)).isEmpty();

    List<String> appended =
        List.of(
            "ALTER TABLE argos.t MODIFY COLUMN x\n  Enum8('a' = 1, 'b' = 2, 'c' = 3)",
            "ALTER TABLE argos.t MODIFY COLUMN IF EXISTS z Enum8('it''s' = -1, 'n' = 0, 'm' = 5),"
                + " MODIFY COLUMN w Enum16('p' = 1000, 'q' = 1001)",
            "-- the same extension again is a no-op\n"
                + "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 2, 'c' = 3)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4)");
    assertThat(SchemaLint.violations(appended, enums)).isEmpty();
    assertThat(enums.column("argos.t", "x").values())
        .containsExactly(
            Map.entry("a", 1), Map.entry("b", 2), Map.entry("c", 3), Map.entry("d", 4));

    List<String> refused =
        List.of(
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 3, 'c' = 2, 'd' = 4)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'c' = 3, 'd' = 4)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum16('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4, 'e' = 2)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4, 'e' = 4)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a', 'b', 'c', 'd', 'e')",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4,"
                + " 'e' = 5) DEFAULT 'a'",
            "ALTER TABLE argos.t MODIFY COLUMN y Enum8('a' = 1)",
            "ALTER TABLE argos.other MODIFY COLUMN x Enum8('a' = 1)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4, 'e' = 5)",
            "ALTER TABLE argos.t MODIFY COLUMN x Enum8('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4,"
                + " 'e' = 200)");

    List<String> violations = SchemaLint.violations(refused, enums);

    assertThat(violations).hasSize(refused.size());
    assertThat(violations.get(0)).contains("renumbers Enum value 'b' (2 to 3)");
    assertThat(violations.get(1)).contains("removes Enum value 'b'");
    assertThat(violations.get(2)).contains("changes the Enum width (Enum8 to Enum16)");
    assertThat(violations.get(3)).contains("explicit, distinct 'name' = number pairs");
    assertThat(violations.get(4)).contains("explicit, distinct 'name' = number pairs");
    assertThat(violations.get(5)).contains("explicit, distinct 'name' = number pairs");
    assertThat(violations.get(6)).contains("no other column property in the same clause");
    assertThat(violations.get(7)).contains("argos.t.y has no earlier Enum definition");
    assertThat(violations.get(8)).contains("argos.other.x has no earlier Enum definition");
    assertThat(violations.get(9)).contains("type change is forbidden");
    assertThat(violations.get(10)).contains("outside the Enum8 range");
    assertThat(enums.column("argos.t", "x").values()).as("refusals change nothing").hasSize(4);

    // A dropped column or table has no definition to extend; a renamed column keeps its own.
    List<String> later =
        List.of(
            "ALTER TABLE argos.t RENAME COLUMN IF EXISTS x TO x2",
            "ALTER TABLE argos.t MODIFY COLUMN x2 Enum8('a' = 1, 'b' = 2, 'c' = 3, 'd' = 4, 'e' = 5)",
            "ALTER TABLE argos.t DROP COLUMN IF EXISTS x2",
            "ALTER TABLE argos.t MODIFY COLUMN x2 Enum8('a' = 1)",
            "DROP TABLE IF EXISTS argos.t",
            "ALTER TABLE argos.t MODIFY COLUMN z Enum8('it''s' = -1)");
    List<String> laterViolations = SchemaLint.violations(later, enums);
    assertThat(laterViolations).hasSize(2);
    assertThat(laterViolations.get(0)).startsWith("statement 4:").contains("argos.t.x2 has no");
    assertThat(laterViolations.get(1)).startsWith("statement 6:").contains("argos.t.z has no");
  }

  @Test
  @DisplayName(
      "T-ST-052 non-idempotent and forbidden statements are reported, one per statement (RENAME"
          + " COLUMN without IF EXISTS and RENAME TABLE/DATABASE included)")
  void violations() {
    List<String> bad =
        List.of(
            "CREATE TABLE argos.t (x UInt8) ENGINE = Memory",
            "CREATE MATERIALIZED VIEW argos.v TO argos.t AS SELECT 1",
            "DROP TABLE argos.t",
            "ALTER TABLE argos.t ADD COLUMN y UInt8",
            "ALTER TABLE argos.t DROP COLUMN y",
            "ALTER TABLE argos.t MODIFY ORDER BY (x, y)",
            "ALTER TABLE argos.t MODIFY COLUMN x UInt16",
            "ALTER TABLE argos.t MODIFY COLUMN IF EXISTS x Nullable(UInt8)",
            "ALTER TABLE argos.t MODIFY COLUMN `x` LowCardinality(String) CODEC(ZSTD(1))",
            "ALTER TABLE argos.t MODIFY TTL ts + INTERVAL 1 DAY",
            "INSERT INTO argos.t VALUES (1)",
            "CREATE OR REPLACE VIEW argos.v AS SELECT 1",
            "ALTER TABLE argos.t RENAME COLUMN a TO b",
            "ALTER TABLE argos.t RENAME COLUMN IF EXISTS a TO b, RENAME COLUMN c TO d",
            "RENAME TABLE argos.a TO argos.b",
            "RENAME DATABASE argos TO argos_old");

    List<String> violations = SchemaLint.violations(bad);

    assertThat(violations).hasSize(bad.size());
    assertThat(violations.get(0)).startsWith("statement 1: CREATE without IF NOT EXISTS");
    assertThat(violations.get(2)).contains("DROP without IF EXISTS");
    assertThat(violations.get(3)).contains("ADD without IF NOT EXISTS");
    assertThat(violations.get(5)).contains("MODIFY ORDER BY is forbidden");
    assertThat(violations.subList(6, 9)).allMatch(v -> v.contains("type change is forbidden"));
    assertThat(violations.get(9)).contains("materialize_ttl_after_modify");
    assertThat(violations.get(10)).contains("not a DDL statement");
    assertThat(violations.get(11)).contains("unsupported CREATE");
    assertThat(violations.get(12)).startsWith("statement 13: RENAME COLUMN without IF EXISTS");
    assertThat(violations.get(13)).startsWith("statement 14: RENAME COLUMN without IF EXISTS");
    assertThat(violations.subList(14, 16))
        .allMatch(v -> v.contains("RENAME is not idempotent (use a 4-step M procedure)"));
  }

  @Test
  @DisplayName(
      "T-ST-052 idempotent forms (RENAME COLUMN IF EXISTS included) and MODIFY COLUMN without a"
          + " type pass; comments and strings are ignored")
  void allowed() {
    List<String> good =
        List.of(
            "CREATE TABLE IF NOT EXISTS argos.t (x UInt8 COMMENT 'DROP TABLE x') ENGINE = Memory",
            "-- CREATE TABLE argos.t\nCREATE DATABASE IF NOT EXISTS argos",
            "DROP VIEW IF EXISTS argos.v",
            "ALTER TABLE argos.t ADD COLUMN IF NOT EXISTS y UInt8, DROP COLUMN IF EXISTS z",
            "ALTER TABLE argos.t MODIFY TTL ts + INTERVAL 7 DAY SETTINGS materialize_ttl_after_modify = 0",
            "ALTER TABLE argos.t MODIFY SETTING ttl_only_drop_parts = 1",
            "ALTER TABLE argos.t MODIFY COLUMN x CODEC(ZSTD(3))",
            "ALTER TABLE argos.t MODIFY COLUMN x COMMENT 'MODIFY COLUMN x UInt16'",
            "ALTER TABLE argos.t MODIFY COLUMN x DEFAULT 0, MODIFY COLUMN y REMOVE TTL",
            "ALTER TABLE argos.t MODIFY COLUMN IF EXISTS x TTL ts + INTERVAL 1 DAY",
            "ALTER TABLE argos.t RENAME COLUMN IF EXISTS a TO b",
            "ALTER TABLE argos.t RENAME COLUMN IF EXISTS a TO b, ADD COLUMN IF NOT EXISTS c UInt8");

    assertThat(SchemaLint.violations(good)).isEmpty();
  }
}
