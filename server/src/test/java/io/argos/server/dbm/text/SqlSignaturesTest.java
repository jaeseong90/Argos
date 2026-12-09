/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The query signature of Database Monitoring (docs/21 section 2, ADR-0011 C-306). */
@Tag("req:C-306")
@Tag("req:C-297")
class SqlSignaturesTest {

  private static final int PG = SqlSignatures.dialect(Vendor.POSTGRESQL);
  private static final int MYSQL = SqlSignatures.dialect(Vendor.MYSQL);
  private static final int MSSQL = SqlSignatures.dialect(Vendor.SQLSERVER);
  private static final int ORACLE = SqlSignatures.dialect(Vendor.ORACLE);

  private static SqlSignatures.Signed sign(String raw, int dialect) {
    return SqlSignatures.sign(raw, dialect, false, "test");
  }

  /** One row of the table: spellings of one query that must share a signature. */
  private record Same(String why, int dialect, List<String> spellings) {}

  @Test
  @DisplayName(
      "T-SV-150a the signature table: literals, the engine's bind markers ($1, :1, :name, @P0,"
          + " ?1), the agent's ?, a SQL Server declaration head, comments and whitespace and IN"
          + " lists give one signature per query and engine; the stored text has no literal")
  void table() {
    List<Same> table =
        List.of(
            new Same(
                "PostgreSQL $n against the agent and a literal",
                PG,
                List.of(
                    "SELECT * FROM orders WHERE id = $1",
                    "SELECT * FROM orders WHERE id = ?",
                    "SELECT * FROM orders WHERE id = 42",
                    "SELECT  *  FROM orders /* hint */ WHERE id = 7")),
            new Same(
                "PostgreSQL several markers and an IN list",
                PG,
                List.of(
                    "SELECT a FROM t WHERE b = $1 AND c IN ($2, $3, $4)",
                    "SELECT a FROM t WHERE b = ? AND c IN (?)",
                    "SELECT a FROM t WHERE b = 'x' AND c IN (1, 2, 3)")),
            new Same(
                "MySQL literals and IN lists",
                MYSQL,
                List.of(
                    "SELECT * FROM t WHERE a = 'x' AND b IN (1,2,3)",
                    "SELECT * FROM t WHERE a = ? AND b IN (?)",
                    "SELECT * FROM t WHERE a = \"y\" AND b IN (9)")),
            new Same(
                "SQL Server declaration head and @P markers",
                MSSQL,
                List.of(
                    "(@P0 nvarchar(4000),@P1 int)SELECT name FROM users WHERE id = @P1 AND x = @P0",
                    "SELECT name FROM users WHERE id = ? AND x = ?",
                    "SELECT name FROM users WHERE id = 5 AND x = N'abc'")),
            new Same(
                "Oracle positional and named binds",
                ORACLE,
                List.of(
                    "SELECT * FROM emp WHERE empno = :1",
                    "SELECT * FROM emp WHERE empno = :empno",
                    "SELECT * FROM emp WHERE empno = ?",
                    "SELECT * FROM emp WHERE empno = 7369")));
    for (Same row : table) {
      SqlSignatures.Signed first = sign(row.spellings().get(0), row.dialect());
      assertThat(first.unparsed()).as(row.why()).isFalse();
      assertThat(first.signature()).as(row.why()).isNotZero();
      for (String s : row.spellings()) {
        SqlSignatures.Signed other = sign(s, row.dialect());
        assertThat(other.signature()).as(row.why() + ": " + s).isEqualTo(first.signature());
        assertThat(other.text()).as(row.why() + ": " + s).isEqualTo(first.text());
      }
      assertThat(first.text()).as(row.why()).doesNotContain("42", "'x'", "7369", "abc");
    }
  }

  @Test
  @DisplayName(
      "T-SV-150b what stays apart: different queries, a different case (case is kept), system"
          + " variables (@@name) and PostgreSQL casts (::type) are not bind markers")
  void apart() {
    assertThat(sign("SELECT * FROM orders WHERE id = 1", PG).signature())
        .isNotEqualTo(sign("SELECT * FROM order_items WHERE id = 1", PG).signature());
    assertThat(sign("select * from t where a = 1", PG).text()).contains("select");
    assertThat(sign("SELECT @@VERSION", MSSQL).text()).contains("@@VERSION");
    assertThat(sign("SELECT x::int FROM t WHERE y = $1", PG).text()).contains("::int");
    assertThat(sign("SELECT x::int FROM t WHERE y = $1", PG).signature())
        .isEqualTo(sign("SELECT x::int FROM t WHERE y = ?", PG).signature());
  }

  @Test
  @DisplayName(
      "T-SV-150c utility statements keep no secret: PASSWORD literals of ALTER ROLE and CREATE"
          + " USER are masked like any literal (docs/21 section 6)")
  void utilityStatements() {
    for (String raw :
        List.of(
            "ALTER ROLE app PASSWORD 'SeCrEt-123'",
            "CREATE USER app WITH PASSWORD 'SeCrEt-123'",
            "ALTER USER app IDENTIFIED BY 'SeCrEt-123'")) {
      SqlSignatures.Signed s = sign(raw, PG);
      if (!s.unparsed()) {
        assertThat(s.text()).as(raw).doesNotContain("SeCrEt");
      } else {
        assertThat(s.text()).isEqualTo(SqlSignatures.UNPARSED);
      }
    }
    // MySQL forms the collector may pass through unredacted (5.6, 5.7, MariaDB).
    for (String raw :
        List.of(
            "SET PASSWORD FOR 'app'@'%' = 'SeCrEt-123'",
            "SET PASSWORD = PASSWORD('SeCrEt-123')",
            "CREATE USER 'app'@'%' IDENTIFIED BY 'SeCrEt-123'",
            "CHANGE MASTER TO MASTER_HOST = 'db1', MASTER_PASSWORD = 'SeCrEt-123'")) {
      SqlSignatures.Signed s = sign(raw, MYSQL);
      assertThat(s.text()).as(raw).doesNotContain("SeCrEt");
    }
  }

  @Test
  @DisplayName(
      "T-SV-150d an unreadable text is never kept: UNPARSED with a signature unique per key; a"
          + " text longer than 16,384 characters is cut and marked, the signature is of the whole"
          + " text; the command is the first keyword")
  void unparsedAndLong() {
    SqlSignatures.Signed a = SqlSignatures.sign("SELECT 'abc", PG, false, "1:a");
    SqlSignatures.Signed b = SqlSignatures.sign("SELECT 'abc", PG, false, "1:b");
    if (a.unparsed()) {
      assertThat(a.text()).isEqualTo(SqlSignatures.UNPARSED);
      assertThat(a.signature()).isNotEqualTo(b.signature());
    } else {
      assertThat(a.text()).doesNotContain("abc");
    }
    StringBuilder longSql = new StringBuilder("SELECT ");
    for (int i = 0; i < 3_000; i++) {
      longSql.append("col_").append(i).append(", ");
    }
    longSql.append("x FROM t");
    SqlSignatures.Signed full = sign(longSql.toString(), PG);
    String longer = longSql + " WHERE z = 1";
    SqlSignatures.Signed other = sign(longer, PG);
    assertThat(full.truncated()).isTrue();
    assertThat(full.text()).hasSize(SqlSignatures.MAX_TEXT);
    assertThat(full.signature()).isNotEqualTo(other.signature());
    assertThat(sign("WITH a AS (SELECT 1) SELECT * FROM a", PG).command()).isEqualTo("WITH");
    assertThat(sign("  update t set a = 1", PG).command()).isEqualTo("UPDATE");
    SqlSignatures.Signed cut = SqlSignatures.sign("SELECT 1", PG, true, "k");
    assertThat(cut.truncated()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-150e signatures are unsigned 64-bit decimals in the API: format and parse round trip"
          + " (values above 2^63 included), malformed text refused")
  void decimal() {
    for (long v : new long[] {1, 42, Long.MAX_VALUE, -1L, Long.MIN_VALUE}) {
      assertThat(SqlSignatures.parse(SqlSignatures.format(v))).isEqualTo(v);
    }
    assertThat(SqlSignatures.format(-1L)).isEqualTo("18446744073709551615");
    for (String bad : List.of("", "-1", "abc", "184467440737095516150", "1 2")) {
      assertThatThrownBy(() -> SqlSignatures.parse(bad))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  @DisplayName(
      "T-SV-150f the APM link premise: the agent's normalized statement signed again with the"
          + " database's dialect gives the database's signature")
  void agentText() {
    String agent = sign("SELECT o.id FROM orders o WHERE o.customer_id = 77", PG).text();
    long fromAgent = SqlSignatures.signature(SqlSignatures.signatureText(agent, PG));
    assertThat(fromAgent)
        .isEqualTo(sign("SELECT o.id FROM orders o WHERE o.customer_id = $1", PG).signature());
  }
}
