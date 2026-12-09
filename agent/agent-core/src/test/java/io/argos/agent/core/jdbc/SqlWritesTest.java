/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.core.trace.Dictionary;
import io.argos.sql.SqlNormalizer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The write classification of 10 §20.1 and ADR-0011 C-311 (normalized texts, cached per id). */
@Tag("req:C-311")
class SqlWritesTest {
  @Test
  @DisplayName(
      "T-AG-103a INSERT, UPDATE, DELETE, MERGE, UPSERT, REPLACE, CALL, EXEC, {call, DDL and"
          + " procedural blocks are writes; SELECT, SET, SHOW, VALUES are reads")
  void keywords() {
    String[] writes = {
      "insert into t (a) values (?)",
      "UPDATE t SET a = ? WHERE id = ?",
      "Delete from t",
      "merge into t using s on (t.id = s.id) when matched then update set a = s.a",
      "upsert into t values (?)",
      "replace into t values (?)",
      "call proc(?)",
      "EXEC dbo.proc ?",
      "execute proc",
      "{call proc(?)}",
      "{?= call fn(?)}",
      "create table t (a int)",
      "alter table t add b int",
      "drop table t",
      "truncate table t",
      "rename table a to b",
      "comment on table t is ?",
      "grant select on t to u",
      "revoke select on t from u",
      "begin update t set a = ?; end;",
      "declare x number; begin null; end;",
      "(insert into t values (?))",
      "  update t set a = ?"
    };
    for (String sql : writes) {
      assertThat(SqlWrites.classify(sql)).as(sql).isTrue();
    }
    String[] reads = {
      "select * from t where a = ?",
      "SELECT a FROM t ORDER BY a",
      "set transaction read only",
      "show tables",
      "values (?)",
      "explain select * from t",
      "with x as (select a from t) select * from x",
      "select updated_at from t",
      "select * from t where name = ? -- deleted",
      "begin",
      "BEGIN TRANSACTION",
      "begin work",
      ""
    };
    for (String sql : reads) {
      assertThat(SqlWrites.classify(sql)).as(sql).isFalse();
    }
  }

  @Test
  @DisplayName(
      "T-AG-103b SELECT ... FOR UPDATE, FOR SHARE, FOR NO KEY UPDATE, FOR KEY SHARE and a WITH"
          + " query with a data-modifying part are writes")
  void lockingReadsAndWith() {
    assertThat(SqlWrites.classify("select * from t where id = ? for update")).isTrue();
    assertThat(SqlWrites.classify("SELECT * FROM t FOR SHARE")).isTrue();
    assertThat(SqlWrites.classify("select * from t for no key update nowait")).isTrue();
    assertThat(SqlWrites.classify("select * from t for key share")).isTrue();
    assertThat(SqlWrites.classify("select * from t for update of t skip locked")).isTrue();
    assertThat(
            SqlWrites.classify(
                "with moved as (delete from a returning *) insert into b select * from moved"))
        .isTrue();
    assertThat(SqlWrites.classify("select * from t for")).isFalse();
    assertThat(SqlWrites.classify("select format from t")).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-103c <unparsed>, placeholders and unknown ids are writes; one class per sql_id is"
          + " cached (the dictionary is read once)")
  void unparsedAndCache() {
    assertThat(SqlWrites.classify(SqlNormalizer.UNPARSED)).isTrue();
    assertThat(SqlWrites.classify("<unknown prepared statement>")).isTrue();
    assertThat(SqlWrites.classify(null)).isTrue();

    final Dictionary dictionary = new Dictionary();
    final AtomicInteger reads = new AtomicInteger();
    SqlWrites writes =
        new SqlWrites(
            new SqlWrites.Texts() {
              @Override
              public String text(long sqlId) {
                reads.incrementAndGet();
                return dictionary.text(sqlId);
              }
            });
    long select = dictionary.id(DictKind.SQL, "select * from t");
    long update = dictionary.id(DictKind.SQL, "update t set a = ?");
    for (int i = 0; i < 100; i++) {
      assertThat(writes.writes(select)).isFalse();
      assertThat(writes.writes(update)).isTrue();
    }
    assertThat(reads.get()).as("one dictionary read per id").isEqualTo(2);
    assertThat(writes.writes(12345L)).as("an id without text").isTrue();
    assertThat(writes.writes(0L)).isTrue();
  }
}
