/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.openapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.InstanceRecord;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.servertest.security.HeaderAuthentication;
import io.argos.servertest.security.matrix.OpenApiSpec;
import io.argos.servertest.security.matrix.RequestFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;

/**
 * T-SEC-49d (ADR-0010 C-276 (4)): every operation of the OpenAPI document that names an application
 * (an {@code {appId}} path parameter or an {@code app} query parameter) or an instance (an {@code
 * {instanceId}} path parameter, PM decision for C-276) is called by a user of the {@code listed}
 * application scope without any grant, with the operation's own role, and must answer 404 {@code
 * not_found} because {@link AppAccessPolicy} refused exactly that application during the request. A
 * new endpoint that forgets the check fails here: it answers something else, or the policy never
 * saw the application.
 *
 * <p>Administrator operations are not called: an administrator is always of the {@code all} scope
 * (the principal cannot be anything else), so the policy never restricts them. The covered and the
 * skipped operations are written to {@code server/build/reports/security/app-scope-sweep.md}.
 *
 * <p>The web layer runs without databases ({@link ContractServer}); the catalogue stub answers
 * every instance id with an instance of the hidden application, so instance-addressed handlers
 * reach the policy too. Global lists filtering out a hidden application need real data: the
 * integration and security suites cover them (T-SV-062f, T-SV-062h, T-SV-062i).
 */
@Tag("req:SEC-49")
@Tag("req:SEC-50")
class AppScopeSweepContractTest {

  /** The application the swept user may not see (no grant names it). */
  static final int HIDDEN_APP = 7_777_001;

  /** The instance every instance id resolves to (of {@link #HIDDEN_APP}). */
  static final int HIDDEN_INSTANCE = 7_777_101;

  private static ContractServer server;
  private static OpenApiSpec spec;

  /** Every policy decision of the running server: application id and the answer. */
  static final ConcurrentLinkedQueue<long[]> DECISIONS = new ConcurrentLinkedQueue<>();

  /** The recording policy: the real decision, remembered. */
  static final class RecordingPolicy extends AppAccessPolicy {

    @Override
    public boolean canSee(ArgosPrincipal principal, long appId) {
      boolean allowed = super.canSee(principal, appId);
      DECISIONS.add(new long[] {appId, allowed ? 1 : 0});
      return allowed;
    }
  }

  /** The recording policy wins over the scanned one. */
  @Configuration
  static class SweepConfig {

    @Bean
    @Primary
    AppAccessPolicy recordingAppAccessPolicy() {
      return new RecordingPolicy();
    }
  }

  @BeforeAll
  static void start() {
    server = ContractServer.start(SweepConfig.class);
    spec = server.spec();
  }

  @AfterAll
  static void stop() {
    CatalogRepository catalog = ContractServer.StubsForMissingBeans.stub(CatalogRepository.class);
    if (catalog != null) {
      Mockito.reset(catalog);
    }
    if (server != null) {
      server.close();
    }
  }

  /** Whether an operation names an application or an instance. */
  static boolean scoped(OpenApiSpec.Operation op) {
    return op.path().contains("{appId}") || op.path().contains("{instanceId}") || hasAppQuery(op);
  }

  private static boolean hasAppQuery(OpenApiSpec.Operation op) {
    for (JsonNode p : parameters(op)) {
      if ("query".equals(p.path("in").asString("")) && "app".equals(p.path("name").asString(""))) {
        return true;
      }
    }
    return false;
  }

  private static List<JsonNode> parameters(OpenApiSpec.Operation op) {
    List<JsonNode> out = new ArrayList<>();
    op.pathParameters().forEach(out::add);
    op.node().path("parameters").forEach(out::add);
    return out;
  }

  @Test
  @DisplayName(
      "T-SEC-49d a listed user without grants gets 404 not_found from AppAccessPolicy on every"
          + " operation that names an application or an instance (OpenAPI sweep)")
  void sweep() {
    CatalogRepository catalog = ContractServer.StubsForMissingBeans.stub(CatalogRepository.class);
    assertThat(catalog).as("the catalogue stub of the web layer").isNotNull();
    when(catalog.instance(anyInt())).thenReturn(Optional.of(hiddenInstance()));

    RequestFactory factory = new RequestFactory(spec);
    Map<String, String> covered = new TreeMap<>();
    Map<String, String> skipped = new TreeMap<>();
    List<String> failures = new ArrayList<>();
    for (OpenApiSpec.Operation op : spec.operations()) {
      if (!scoped(op)) {
        continue;
      }
      String role = op.role().orElse("");
      if (role.equals("admin")) {
        skipped.put(op.key(), "admin: always the all scope");
        continue;
      }
      if (!role.equals("viewer") && !role.equals("operator")) {
        failures.add(op.key() + ": role " + role + " is not viewer, operator or admin");
        continue;
      }
      ApiTestClient client =
          server
              .client(role)
              .header(HeaderAuthentication.APP_SCOPE_HEADER, "listed")
              .header(HeaderAuthentication.APP_GRANTS_HEADER, "");
      DECISIONS.clear();
      ApiResponse response =
          client.send(op.method(), path(op), factory.request(op).body(), Map.of());
      boolean refused =
          DECISIONS.stream().anyMatch(d -> d[0] == HIDDEN_APP && d[1] == 0)
              && DECISIONS.stream().noneMatch(d -> d[1] == 1);
      String code = response.errorCode().orElse("");
      if (response.status() != 404 || !code.equals("not_found") || !refused) {
        failures.add(
            op.key()
                + ": status "
                + response.status()
                + " "
                + code
                + ", policy refused the application: "
                + refused);
      } else {
        covered.put(op.key(), role);
      }
    }
    writeReport(covered, skipped, failures);
    assertThat(failures).as("operations that do not refuse a hidden application").isEmpty();
    assertThat(covered.keySet())
        .as("the sweep is not vacuous")
        .contains(
            "GET /api/v1/apps/{appId}",
            "GET /api/v1/apps/{appId}/xlog",
            "GET /api/v1/search",
            "GET /api/v1/transactions/{txId}",
            "GET /api/v1/reports",
            "GET /api/v1/alerts/events",
            "GET /api/v1/instances/{instanceId}",
            "POST /api/v1/instances/{instanceId}/commands",
            // ADR-0010 C-279: the command cooldowns and the profiling sessions of an instance.
            "GET /api/v1/instances/{instanceId}/commands/cooldowns",
            "GET /api/v1/instances/{instanceId}/profiling-sessions");
  }

  /** The operation's path: the hidden application and instance, plausible keys and query. */
  private static String path(OpenApiSpec.Operation op) {
    String path = op.path();
    List<String> query = new ArrayList<>();
    Instant to = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Instant from = to.minus(1, ChronoUnit.HOURS);
    boolean appQuery = false;
    for (JsonNode p : parameters(op)) {
      String name = p.path("name").asString("");
      String in = p.path("in").asString("");
      if (in.equals("path")) {
        String value =
            switch (name) {
              case "appId" -> Integer.toString(HIDDEN_APP);
              case "instanceId" -> Integer.toString(HIDDEN_INSTANCE);
              // Group, service, SQL, host and transaction keys are unsigned decimals.
              default -> "1";
            };
        path = path.replace("{" + name + "}", value);
      } else if (in.equals("query")) {
        if (name.equals("app")) {
          appQuery = true;
        } else if (p.path("required").asBoolean(false)) {
          String value =
              switch (name) {
                case "from" -> from.toString();
                case "to" -> to.toString();
                case "q" -> "checkout";
                default -> "1";
              };
          query.add(encode(name) + "=" + encode(value));
        }
      }
    }
    if (appQuery) {
      query.add("app=" + HIDDEN_APP);
    }
    return query.isEmpty() ? path : path + "?" + String.join("&", query);
  }

  private static InstanceRecord hiddenInstance() {
    Instant now = Instant.now();
    return new InstanceRecord(
        HIDDEN_INSTANCE,
        HIDDEN_APP,
        "hidden-1",
        "host",
        1,
        "21",
        "vendor",
        "Linux",
        "none",
        false,
        "1.0.0",
        1,
        null,
        "masked",
        "off",
        "drop",
        "masked",
        null,
        List.of(),
        0,
        now,
        now,
        now,
        null,
        null);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static void writeReport(
      Map<String, String> covered, Map<String, String> skipped, List<String> failures) {
    StringBuilder out = new StringBuilder();
    out.append("# Application scope sweep (T-SEC-49d, ADR-0010 C-276)\n\n");
    out.append("A `listed` user without grants, the operation's own role, application ")
        .append(HIDDEN_APP)
        .append(" (instance ")
        .append(HIDDEN_INSTANCE)
        .append("). Expected: 404 `not_found` refused by `AppAccessPolicy`.\n\n");
    out.append("## Covered (")
        .append(covered.size())
        .append(")\n\n| Operation | Role |\n|---|---|\n");
    covered.forEach((k, v) -> out.append("| `").append(k).append("` | ").append(v).append(" |\n"));
    out.append("\n## Not called (").append(skipped.size()).append(")\n\n| Operation | Reason |\n");
    out.append("|---|---|\n");
    skipped.forEach((k, v) -> out.append("| `").append(k).append("` | ").append(v).append(" |\n"));
    out.append("\n## Failures (").append(failures.size()).append(")\n\n");
    failures.forEach(f -> out.append("- ").append(f).append('\n'));
    Path report =
        Path.of(
            System.getProperty("argos.repositoryRoot", ".."),
            "server",
            "build",
            "reports",
            "security",
            "app-scope-sweep.md");
    try {
      Files.createDirectories(report.getParent());
      Files.writeString(report, out.toString(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    System.out.println("[c276-sweep] covered=" + covered.size() + " skipped=" + skipped.size());
  }
}
