/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.argos.server.integrations.fixture.ConstantSql;
import io.argos.server.integrations.fixture.DynamicSql;
import io.argos.server.integrations.fixture.RawStatement;
import io.argos.server.integrations.fixture.ServerPackageInPortable;
import io.argos.server.integrations.fixture.SpringInPortable;
import io.argos.server.integrations.jdbc.TargetConnection;
import io.argos.server.integrations.spi.FixedSql;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The code rules of the integrations runner (ADR-0011 C-295 (4), SEC-100 (3), and the PM's
 * portability rule of 2026-12-07; T-SV-149):
 *
 * <ol>
 *   <li>Portability: the core ({@code io.argos.server.integrations..} except {@code .embedded})
 *       depends only on the JDK (with JDBC), SLF4J, JSpecify, {@code entity.api}, {@code
 *       metricstore.api} and itself: no Spring, no other server package. A later work order moves
 *       it into its own module without rewriting.
 *   <li>Fixed SQL: {@link FixedSql#of} is called only from static initializers, so every SQL text a
 *       collector runs is a constant of the code.
 *   <li>Statements: in the integrations packages only {@link TargetConnection} creates or runs JDBC
 *       statements (from {@link FixedSql} texts).
 * </ol>
 *
 * Each rule has a negative fixture ({@code io.argos.server.integrations.fixture}, this source set)
 * that must violate it.
 */
@Tag("req:SEC-100")
@Tag("req:C-295")
class IntegrationRulesTest {

  /** The portable core. */
  static final DescribedPredicate<JavaClass> PORTABLE =
      DescribedPredicate.describe(
          "the portable integrations core",
          c ->
              c.getPackageName().startsWith("io.argos.server.integrations")
                  && !c.getPackageName().startsWith("io.argos.server.integrations.embedded"));

  private static final Set<String> ALLOWED_PREFIXES =
      Set.of(
          "java.",
          "javax.sql.",
          "javax.net.",
          "javax.security.",
          "org.slf4j.",
          "org.jspecify.",
          "io.argos.server.entity.api.",
          "io.argos.server.metricstore.api.");

  static final ArchRule PORTABLE_CORE =
      classes()
          .that(PORTABLE)
          .should()
          .onlyDependOnClassesThat(
              DescribedPredicate.describe(
                  "reside in the JDK, SLF4J, JSpecify, entity.api, metricstore.api or the core",
                  c ->
                      c.isPrimitive()
                          || c.isArray()
                          || PORTABLE.test(c)
                          || ALLOWED_PREFIXES.stream().anyMatch(p -> c.getName().startsWith(p))))
          .because(
              "the collector SPI and runner core must move out of the server without rewriting"
                  + " (PM rule of 2026-12-07, C-295 (4))");

  static final ArchRule FIXED_SQL_ONLY_IN_STATIC_INITIALIZERS =
      classes()
          .should(
              new ArchCondition<JavaClass>("call FixedSql.of only in static initializers") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (JavaMethodCall call : type.getMethodCallsFromSelf()) {
                    if (call.getTargetOwner().isEquivalentTo(FixedSql.class)
                        && call.getName().equals("of")
                        && !call.getOrigin().getName().equals("<clinit>")) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type,
                              call.getDescription()
                                  + ": a SQL text for a monitored database is built at run time"
                                  + " (SEC-100 (3))"));
                    }
                  }
                }
              })
          .because("collectors run only SQL texts fixed in the code (docs/20 section 8)");

  private static final Set<String> CONNECTION_METHODS =
      Set.of("prepareStatement", "createStatement", "prepareCall", "nativeSQL");

  private static final Set<String> STATEMENT_METHODS =
      Set.of(
          "execute",
          "executeQuery",
          "executeUpdate",
          "executeLargeUpdate",
          "addBatch",
          "executeBatch");

  static final ArchRule STATEMENTS_ONLY_IN_TARGET_CONNECTION =
      classes()
          .that(PORTABLE)
          .and(
              DescribedPredicate.describe(
                  "are not TargetConnection", c -> !c.isEquivalentTo(TargetConnection.class)))
          .should(
              new ArchCondition<JavaClass>("not create or run JDBC statements") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (JavaMethodCall call : type.getMethodCallsFromSelf()) {
                    JavaClass owner = call.getTargetOwner();
                    boolean connection =
                        owner.isAssignableTo(java.sql.Connection.class)
                            && CONNECTION_METHODS.contains(call.getName());
                    boolean statement =
                        owner.isAssignableTo(java.sql.Statement.class)
                            && STATEMENT_METHODS.contains(call.getName());
                    if (connection || statement) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type,
                              call.getDescription()
                                  + ": only TargetConnection runs statements on a monitored"
                                  + " database (SEC-100 (3))"));
                    }
                  }
                }
              })
          .because("statements are created from FixedSql texts in one place");

  private static JavaClasses serverClasses() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .withImportOption(location -> !location.contains("/archTest/"))
        .importPackages("io.argos.server");
  }

  @Test
  @DisplayName(
      "T-SV-149a the portable integrations core uses no Spring and no server package besides"
          + " entity.api and metricstore.api")
  void portableCore() {
    JavaClasses classes = serverClasses();
    assertThat(classes.contain("io.argos.server.integrations.runner.IntegrationRunner")).isTrue();
    assertThat(classes.contain(SpringInPortable.class)).isFalse();
    PORTABLE_CORE.check(classes);
  }

  @Test
  @DisplayName(
      "T-SV-149a negative fixtures: a Spring bean and a server package in the core violate the"
          + " rule")
  void portableCoreFixtures() {
    EvaluationResult spring =
        PORTABLE_CORE.evaluate(new ClassFileImporter().importClasses(SpringInPortable.class));
    assertThat(spring.hasViolation()).isTrue();
    assertThat(spring.getFailureReport().getDetails())
        .anyMatch(d -> d.contains("org.springframework.stereotype.Component"));
    EvaluationResult server =
        PORTABLE_CORE.evaluate(
            new ClassFileImporter().importClasses(ServerPackageInPortable.class));
    assertThat(server.hasViolation()).isTrue();
    assertThat(server.getFailureReport().getDetails())
        .anyMatch(d -> d.contains("io.argos.server.config.ArgosProperties"));
  }

  @Test
  @DisplayName("T-SV-149b every FixedSql of the server is made in a static initializer")
  void fixedSql() {
    JavaClasses classes = serverClasses();
    FIXED_SQL_ONLY_IN_STATIC_INITIALIZERS.check(classes);
    // Not vacuous: the connection item and the connector make their texts this way.
    assertThat(
            classes.stream()
                .flatMap(c -> c.getMethodCallsFromSelf().stream())
                .filter(call -> call.getTargetOwner().isEquivalentTo(FixedSql.class))
                .count())
        .isGreaterThan(5);
  }

  @Test
  @DisplayName(
      "T-SV-149b negative fixture: a SQL text built in a method violates the rule; a constant"
          + " passes")
  void fixedSqlFixtures() {
    assertThat(
            FIXED_SQL_ONLY_IN_STATIC_INITIALIZERS
                .evaluate(new ClassFileImporter().importClasses(DynamicSql.class))
                .hasViolation())
        .isTrue();
    assertThat(
            FIXED_SQL_ONLY_IN_STATIC_INITIALIZERS
                .evaluate(new ClassFileImporter().importClasses(ConstantSql.class))
                .hasViolation())
        .isFalse();
  }

  @Test
  @DisplayName("T-SV-149c only TargetConnection creates and runs statements in the integrations")
  void statements() {
    STATEMENTS_ONLY_IN_TARGET_CONNECTION.check(serverClasses());
  }

  @Test
  @DisplayName("T-SV-149c negative fixture: a raw statement in the integrations violates the rule")
  void statementFixture() {
    EvaluationResult raw =
        STATEMENTS_ONLY_IN_TARGET_CONNECTION.evaluate(
            new ClassFileImporter().importClasses(RawStatement.class));
    assertThat(raw.hasViolation()).isTrue();
    assertThat(raw.getFailureReport().getDetails()).anyMatch(d -> d.contains("createStatement"));
  }
}
