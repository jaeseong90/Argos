/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.argos.server.integrations.collectors.oracle.fixture.StrayOracleSql;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.spi.FixedSql;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SEC-112: the Oracle collectors read only the views of {@link OracleViews#ALLOWED} and never an
 * object of the Diagnostics or Tuning Pack (ADR-0011 C-298): a static check of every statement text
 * ({@link OracleViews#violations}) and an ArchUnit rule that every statement of the Oracle
 * collector package is a constant of {@link OracleSql} (so the static check sees them all). The
 * rule and the checker each have negative cases that must be caught.
 */
@Tag("req:C-298")
@Tag("req:SEC-100")
class OracleViewAllowListTest {

  private static final String PACKAGE = "io.argos.server.integrations.collectors.oracle";

  /** Only OracleSql makes FixedSql in the Oracle package, and the package uses no other one. */
  static final ArchRule STATEMENTS_ONLY_IN_ORACLE_SQL =
      classes()
          .that()
          .resideInAPackage(PACKAGE + "..")
          .and()
          .doNotHaveFullyQualifiedName(OracleSql.class.getName())
          .should(
              new ArchCondition<JavaClass>(
                  "neither make a FixedSql nor read one that is not a constant of OracleSql") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (JavaMethodCall call : type.getMethodCallsFromSelf()) {
                    if (call.getTargetOwner().isEquivalentTo(FixedSql.class)
                        && call.getName().equals("of")) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type,
                              call.getDescription()
                                  + ": an Oracle statement outside OracleSql escapes the view"
                                  + " allow-list check (C-298)"));
                    }
                  }
                  for (JavaFieldAccess access : type.getFieldAccessesFromSelf()) {
                    boolean fixedSql =
                        access.getTarget().getRawType().isEquivalentTo(FixedSql.class);
                    if (fixedSql && !access.getTargetOwner().isEquivalentTo(OracleSql.class)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type,
                              access.getDescription()
                                  + ": an Oracle collector runs a statement that is not in"
                                  + " OracleSql (C-298)"));
                    }
                  }
                }
              })
          .because("the view allow-list check reads the constants of OracleSql (C-298)");

  private static JavaClasses serverClasses() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .withImportOption(location -> !location.contains("/archTest/"))
        .importPackages("io.argos.server.integrations");
  }

  /** Every FixedSql constant of a class, by field name. */
  private static Map<String, String> statements(Class<?> type) throws IllegalAccessException {
    Map<String, String> out = new LinkedHashMap<>();
    for (Field f : type.getDeclaredFields()) {
      if (f.getType() == FixedSql.class && Modifier.isStatic(f.getModifiers())) {
        f.setAccessible(true);
        out.put(type.getSimpleName() + "." + f.getName(), ((FixedSql) f.get(null)).text());
      }
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SEC-112a every Oracle statement (OracleSql and the connection item's) reads only allowed"
          + " views and names no Diagnostics or Tuning Pack object, also not in a literal")
  void statementsUseOnlyAllowedViews() throws Exception {
    Map<String, String> all = new LinkedHashMap<>(statements(OracleSql.class));
    Map<String, String> connection = statements(ConnectionItem.class);
    assertThat(connection).containsKey("ConnectionItem.ORACLE");
    all.put("ConnectionItem.ORACLE", connection.get("ConnectionItem.ORACLE"));
    // Not vacuous: the collectors' statements are all there.
    assertThat(all).hasSizeGreaterThan(30);
    List<String> problems = new ArrayList<>();
    all.forEach(
        (name, text) -> {
          for (String v : OracleViews.violations(text)) {
            problems.add(name + ": " + v);
          }
        });
    assertThat(problems).isEmpty();
    // The allow list itself holds no pack object.
    for (String view : OracleViews.ALLOWED) {
      assertThat(OracleViews.FORBIDDEN_PREFIXES).noneMatch(view::startsWith);
    }
  }

  @Test
  @DisplayName(
      "T-SEC-112b negative texts: AWR (DBA_HIST_*), ASH, SQL Monitor, metric views, DBMS_*"
          + " packages, X$ tables, GV$ views, an unlisted dictionary view in a FROM list, a"
          + " join, a scalar subquery, a literal and a comment are each caught")
  void checkerCatches() {
    List<String> bad =
        List.of(
            "SELECT * FROM dba_hist_sqlstat",
            "SELECT * FROM SYS.DBA_HIST_ACTIVE_SESS_HISTORY h",
            "SELECT sample_time FROM v$active_session_history",
            "SELECT * FROM gv$active_session_history",
            "SELECT * FROM v$ash_info",
            "SELECT sql_id FROM v$sql_monitor",
            "SELECT * FROM v$sql_plan_monitor",
            "SELECT * FROM v$sysmetric",
            "SELECT * FROM v$metric_history",
            "SELECT * FROM TABLE(dbms_xplan.display_cursor(?, ?))",
            "SELECT dbms_sqltune.report_sql_monitor(?) FROM dual",
            "SELECT * FROM sys.x$ksppi",
            "SELECT * FROM gv$sqlstats",
            "SELECT * FROM dba_users",
            "SELECT * FROM v$session s, v$process p WHERE p.addr = s.paddr",
            "SELECT * FROM v$session s JOIN v$sql_bind_capture b ON b.sql_id = s.sql_id",
            "SELECT (SELECT COUNT(*) FROM dba_audit_trail) FROM dual",
            "SELECT 'V$ACTIVE_SESSION_HISTORY' FROM dual",
            "SELECT * FROM all_tables",
            "SELECT * FROM v_$sql_monitor",
            // a pack name is refused anywhere in the text sent to the server, comments included
            "SELECT s.sid FROM v$session s -- see dba_hist_active_sess_history\n");
    for (String text : bad) {
      assertThat(OracleViews.violations(text)).as(text).isNotEmpty();
    }
    assertThat(
            OracleViews.violations(
                "SELECT s.sid FROM v$session s LEFT JOIN v$transaction t ON t.addr = s.taddr"
                    + " WHERE s.type = 'USER' AND s.username <> 'X' -- sessions of users\n"))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "T-SEC-112c every FixedSql of the Oracle collector package is a constant of OracleSql")
  void onlyOracleSql() {
    JavaClasses classes = serverClasses();
    assertThat(classes.contain(OracleSql.class)).isTrue();
    assertThat(classes.contain(OracleMetricsItem.class)).isTrue();
    STATEMENTS_ONLY_IN_ORACLE_SQL.check(classes);
  }

  @Test
  @DisplayName(
      "T-SEC-112c negative fixture: a statement made outside OracleSql and one read from another"
          + " package violate the rule")
  void onlyOracleSqlFixture() {
    EvaluationResult r =
        STATEMENTS_ONLY_IN_ORACLE_SQL.evaluate(
            new ClassFileImporter().importClasses(StrayOracleSql.class));
    assertThat(r.hasViolation()).isTrue();
    assertThat(r.getFailureReport().getDetails())
        .anyMatch(d -> d.contains("FixedSql.of"))
        .anyMatch(d -> d.contains("ConstantSql.VERSION"));
  }
}
