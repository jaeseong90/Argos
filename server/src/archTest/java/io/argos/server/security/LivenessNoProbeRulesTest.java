/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import io.argos.server.security.fixture.ProbingLiveness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SEC-130 (SEC-129, ADR-0011 C-320, DSN-02-22), static part: the liveness judgement of the
 * instance states never reaches out to the application hosts. The session package (the state
 * machine, the tracker, the monitor, the evidence) depends on no network client API: no sockets,
 * channels, HTTP clients, URL connections or reachability checks. It judges from what the agents
 * send only (heartbeats, the stream's end, metric batches) and the server's own command router.
 */
@Tag("req:SEC-129")
@Tag("req:C-320")
class LivenessNoProbeRulesTest {

  static final ArchRule LIVENESS_DOES_NOT_PROBE =
      noClasses()
          .that()
          .resideInAPackage("io.argos.server.session..")
          .or()
          .haveSimpleName("ProbingLiveness")
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.net.Socket")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.net.InetSocketAddress")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.net.URLConnection")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.net.HttpURLConnection")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.net.http.HttpClient")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.net.DatagramSocket")
          .orShould()
          .dependOnClassesThat()
          .resideInAPackage("java.nio.channels..")
          .orShould()
          .callMethod("java.net.InetAddress", "isReachable", "int")
          .because(
              "the server judges liveness from what the agents send; it never probes an"
                  + " application host (ADR-0011 C-320, SEC-129, DSN-02-22)");

  /** The production classes of the server's session package. */
  private static JavaClasses sessionClasses() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .withImportOption(location -> !location.contains("/archTest/"))
        .importPackages("io.argos.server.session");
  }

  @Test
  @DisplayName(
      "T-SEC-130 the liveness code (io.argos.server.session) uses no socket, channel, HTTP client,"
          + " URL connection or reachability check")
  void livenessDoesNotProbe() {
    JavaClasses classes = sessionClasses();
    assertThat(classes.stream().anyMatch(c -> c.getSimpleName().equals("InstanceStateTracker")))
        .as("not vacuous")
        .isTrue();
    LIVENESS_DOES_NOT_PROBE.check(classes);
  }

  @Test
  @DisplayName("T-SEC-130 negative fixture: a liveness check that connects to the app violates it")
  void probingFixtureViolates() {
    EvaluationResult result =
        LIVENESS_DOES_NOT_PROBE.evaluate(
            new ClassFileImporter().importClasses(ProbingLiveness.class));
    assertThat(result.hasViolation()).isTrue();
    assertThat(result.getFailureReport().getDetails()).anyMatch(d -> d.contains("java.net.Socket"));
  }
}
