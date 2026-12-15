/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static io.argos.server.testing.hostagent.OtlpRequests.hostScrape;
import static io.argos.server.testing.hostagent.OtlpRequests.request;
import static io.argos.server.testing.hostagent.OtlpRequests.resource;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.logs.v1.LogRecord;
import io.argos.server.otlp.proto.logs.v1.ResourceLogs;
import io.argos.server.otlp.proto.logs.v1.ScopeLogs;
import io.argos.server.otlp.proto.resource.v1.Resource;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.hostagent.OtlpClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * Remote collection settings of the host agent on the real server with PostgreSQL and ClickHouse
 * (docs/27 section 3.3.11, ADR-0011 C-342, C-343 (5), C-344 (2), SEC-145): collection profiles and
 * their checks, assignments and token defaults, the host-token settings endpoints (body, ETag, 304,
 * 401, 403, 429, no cookie, no-store, no CSRF), status reports with the rejection audit, the host
 * list and detail fields, the log sources and the remote mode of the configuration generator.
 *
 * <p>The server runs on {@link HostAgentIntakeIT.OffsetClock} so the tests skip the 10-second
 * window per host without waiting.
 */
@Tag("integration")
@Tag("req:C-342")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HostAgentSettingsIT {

  static final HostAgentIntakeIT.OffsetClock CLOCK = new HostAgentIntakeIT.OffsetClock();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static OtlpClient otlp;
  private static HttpClient http;
  private static String token;
  private static String tokenId;
  private static String otherToken;
  private static String profileId;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.auth.access-ttl", "6h");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    operator = login(users.create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());
    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    ApiResponse r =
        admin.post(
            "/api/v1/admin/host-agents/tokens",
            Map.of("name", "it-settings", "expires_in_days", 30));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    token = r.json().path("data").path("token").asString();
    tokenId = r.json().path("data").path("token_id").asString();
    otherToken =
        admin
            .post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-settings-other"))
            .json()
            .path("data")
            .path("token")
            .asString();
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    assertThat(c.login(user.username(), user.password()).status()).isEqualTo(200);
    return c;
  }

  @AfterAll
  static void stop() {
    if (otlp != null) {
      otlp.close();
    }
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  // --- helpers ----------------------------------------------------------------------------------

  private static void skipWindow() {
    CLOCK.jumpTo(CLOCK.instant().plusSeconds(11));
  }

  private static HttpResponse<String> getSettings(
      @Nullable String bearer, @Nullable String host, @Nullable String ifNoneMatch)
      throws Exception {
    String url = admin.baseUrl() + "/api/v1/host-agent/settings";
    if (host != null) {
      url += "?host=" + host;
    }
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", "argos-host-agent-sync/0.2.0")
            .GET();
    if (bearer != null) {
      b.header("Authorization", "Bearer " + bearer);
    }
    if (ifNoneMatch != null) {
      b.header("If-None-Match", ifNoneMatch);
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static HttpResponse<String> postStatus(@Nullable String bearer, String body)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(admin.baseUrl() + "/api/v1/host-agent/settings/status"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "text/plain; charset=utf-8")
            .header("User-Agent", "argos-host-agent-sync/0.2.0")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (bearer != null) {
      b.header("Authorization", "Bearer " + bearer);
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static JsonNode hostRow(String name) {
    for (JsonNode r : admin.get("/api/v1/hosts?q=" + name).json().path("data").path("hosts")) {
      if (r.path("name").asString().equals(name)) {
        return r;
      }
    }
    return null;
  }

  private static String entityOf(String name) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(() -> hostRow(name) != null);
    return hostRow(name).path("entity_id").asString();
  }

  /** One OTLP metrics report of {@code hostName} with {@code tokenValue} (binds the host). */
  private static void report(String tokenValue, String hostName, String agentVersion) {
    Instant at = CLOCK.instant();
    Map<String, String> attrs = host(hostName, "argos.agent.version", agentVersion);
    Map<String, Double> cpu = new LinkedHashMap<>();
    cpu.put("user", 1.0);
    cpu.put("system", 0.0);
    cpu.put("idle", 9.0);
    OtlpClient.Result r =
        otlp.export(
            tokenValue, request(resource(attrs, hostScrape(at.minusSeconds(60), at, cpu, 1.0))));
    assertThat(r.accepted()).as(r.toString()).isTrue();
  }

  private static List<List<Object>> rows(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<List<Object>> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) {
            row.add(rs.getObject(i));
          }
          out.add(row);
        }
      }
      return out;
    }
  }

  private static List<String> details(ApiResponse r) {
    List<String> out = new ArrayList<>();
    for (JsonNode d : r.json().path("error").path("details")) {
      out.add(d.path("field").asString() + ":" + d.path("reason").asString());
    }
    return out;
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-791: collection profiles: Default is built in (--top-processes 20), a profile is"
          + " created at version 1 with normalised lines, bad options are 400 with one detail per"
          + " line (a remote log path with [ ] is log_path_brackets) and the first problem in the"
          + " message, a save returns the default-policy warnings, names are unique, the version moves only with the options, a stale version"
          + " is 409, Default cannot be deleted, operators get 403, every change is audited")
  void profiles() {
    ApiResponse list = admin.get("/api/v1/admin/host-agents/profiles");
    assertThat(list.status()).isEqualTo(200);
    JsonNode def = list.json().path("data").get(0);
    assertThat(def.path("name").asString()).isEqualTo("Default");
    assertThat(def.path("built_in").asBoolean()).isTrue();
    assertThat(def.path("options").asString()).isEqualTo("--top-processes 20\n");
    assertThat(def.path("id").asString())
        .isEqualTo(HostSettingsService.DEFAULT_PROFILE_ID.toString());

    ApiResponse bad =
        admin.post(
            "/api/v1/admin/host-agents/profiles",
            Map.of(
                "name",
                "web",
                "options",
                "--env prod\n--server a:4317\n--top-processes 99\n--log /etc/shadow\n"
                    + "--log /var/log/*[access_log]*"));
    assertThat(bad.status()).as(bad.toString()).isEqualTo(400);
    assertThat(details(bad))
        .containsExactly(
            "options[2]:option_not_remote",
            "options[3]:top_processes_invalid",
            "options[4]:log_path_denied",
            "options[5]:log_path_brackets");
    assertThat(bad.json().path("error").path("message").asString())
        .startsWith("The options are invalid: line 2: ")
        .endsWith("; 3 more in the details");
    ApiResponse bracketed =
        admin.post(
            "/api/v1/admin/host-agents/profiles",
            Map.of("name", "web", "options", "--nginx-access-log /var/log/nginx/access[12].log"));
    assertThat(details(bracketed)).containsExactly("options[1]:log_path_brackets");
    assertThat(bracketed.json().path("error").path("message").asString())
        .contains("[ ]")
        .contains("remote settings");

    ApiResponse created =
        admin.post(
            "/api/v1/admin/host-agents/profiles",
            Map.of(
                "name",
                "web",
                "description",
                "nginx front",
                "options",
                """
                --process nginx
                --env prod
                --top-processes 10
                --nginx-access-log /var/log/nginx/access.log
                --log /opt/shop/logs/*.log=shop
                --journald"""));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode p = created.json().path("data");
    profileId = p.path("id").asString();
    assertThat(p.path("version").asInt()).isEqualTo(1);
    assertThat(p.path("warnings").isArray()).isTrue();
    assertThat(p.path("warnings")).isEmpty();
    assertThat(p.path("lines").toString())
        .isEqualTo(
            "[\"--env prod\",\"--top-processes 10\",\"--process nginx=^nginx$\","
                + "\"--log /opt/shop/logs/*.log=shop\","
                + "\"--nginx-access-log /var/log/nginx/access.log\",\"--journald\"]");
    assertThat(admin.post("/api/v1/admin/host-agents/profiles", Map.of("name", "WEB")).status())
        .isEqualTo(409);

    ApiResponse described =
        admin.put(
            "/api/v1/admin/host-agents/profiles/" + profileId,
            Map.of("description", "nginx front ends"));
    assertThat(described.json().path("data").path("version").asInt()).isEqualTo(1);
    ApiResponse changed =
        admin.put(
            "/api/v1/admin/host-agents/profiles/" + profileId,
            Map.of(
                "version",
                1,
                "options",
                """
                --env prod
                --top-processes 10
                --process nginx
                --nginx-access-log /var/log/nginx/access.log
                --log /opt/shop/logs/*.log=shop
                --journald
                --http-check shop=https://shop.example/health"""));
    assertThat(changed.status()).as(changed.toString()).isEqualTo(200);
    assertThat(changed.json().path("data").path("version").asInt()).isEqualTo(2);
    // A path a host with the default local policy refuses is saved, and the save says so.
    ApiResponse warned =
        admin.post(
            "/api/v1/admin/host-agents/profiles",
            Map.of("name", "etc-app", "options", "--log /etc/app/app.log"));
    assertThat(warned.status()).as(warned.toString()).isEqualTo(201);
    JsonNode w = warned.json().path("data").path("warnings").get(0);
    assertThat(w.path("line").asInt()).isEqualTo(1);
    assertThat(w.path("option").asString()).isEqualTo("--log");
    assertThat(w.path("code").asString()).isEqualTo("log_root_not_default");
    assertThat(
            admin
                .delete(
                    "/api/v1/admin/host-agents/profiles/"
                        + warned.json().path("data").path("id").asString())
                .status())
        .isEqualTo(204);
    ApiResponse stale =
        admin.put(
            "/api/v1/admin/host-agents/profiles/" + profileId,
            Map.of("version", 1, "options", "--env prod"));
    assertThat(stale.status()).isEqualTo(409);
    assertThat(details(stale)).containsExactly("version:stale");

    ApiResponse deleteDefault =
        admin.delete(
            "/api/v1/admin/host-agents/profiles/" + HostSettingsService.DEFAULT_PROFILE_ID);
    assertThat(deleteDefault.status()).isEqualTo(409);
    assertThat(details(deleteDefault)).containsExactly("profile:built_in");
    assertThat(operator.get("/api/v1/admin/host-agents/profiles").status()).isEqualTo(403);

    ApiResponse preview =
        admin.post(
            "/api/v1/admin/host-agents/profiles/preview",
            Map.of("options", "--top-processes 5\n--log /etc/app/app.log"));
    assertThat(preview.status()).isEqualTo(200);
    JsonNode pv = preview.json().path("data");
    assertThat(pv.path("valid").asBoolean()).isTrue();
    assertThat(pv.path("warnings").get(0).path("code").asString())
        .isEqualTo("log_root_not_default");
    assertThat(pv.path("config").asString())
        .contains("argos.settings.mode")
        .contains("'remote'")
        .doesNotContain("argos_h_");
    assertThat(pv.path("settings_body").asString())
        .startsWith("# argos-host-settings 1\n# profile (preview)\n# version 0\n");

    assertThat(AuditLog.rows(env, "HOST_AGENT_PROFILE_CHANGED"))
        .filteredOn(a -> profileId.equals(a.targetId()))
        .extracting(AuditLog.Row::reason)
        .contains("created", "updated");
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-792: GET /host-agent/settings with a host token: 200 text/plain with the body, the"
          + " ETag and no-store and no cookie; 304 for the same ETag; 401 without, with a bad or a"
          + " revoked token; 400 without a host; 429 with Retry-After within 10 s for one host")
  void settingsEndpoint() throws Exception {
    assertThat(getSettings(null, "settings-a", null).statusCode()).isEqualTo(401);
    assertThat(getSettings("argos_h_" + "x".repeat(40), "settings-a", null).statusCode())
        .isEqualTo(401);
    assertThat(getSettings(token, null, null).statusCode()).isEqualTo(400);

    HttpResponse<String> ok = getSettings(token, "Settings-A.", null);
    assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
    assertThat(ok.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
    assertThat(ok.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    assertThat(ok.headers().allValues("Set-Cookie")).isEmpty();
    String etag = ok.headers().firstValue("ETag").orElseThrow();
    assertThat(etag).isEqualTo("\"" + HostSettingsService.DEFAULT_PROFILE_ID + "-1\"");
    assertThat(ok.body())
        .isEqualTo("# argos-host-settings 1\n# profile Default\n# version 1\n--top-processes 20\n");

    HttpResponse<String> limited = getSettings(token, "settings-a", etag);
    assertThat(limited.statusCode()).isEqualTo(429);
    assertThat(limited.headers().firstValue("Retry-After")).contains("10");
    skipWindow();
    HttpResponse<String> same = getSettings(token, "settings-a", etag);
    assertThat(same.statusCode()).isEqualTo(304);
    assertThat(same.body()).isEmpty();

    JsonNode issued =
        admin
            .post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-settings-revoked"))
            .json()
            .path("data");
    String revoked = issued.path("token").asString();
    String revokedId = issued.path("token_id").asString();
    assertThat(admin.delete("/api/v1/admin/host-agents/tokens/" + revokedId).status())
        .isIn(200, 204);
    assertThat(getSettings(revoked, "settings-r", null).statusCode()).isEqualTo(401);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-793: the effective profile is the host's assignment, else its token's default, else"
          + " Default; a host bound to another token gets 403; assignments are audited")
  void effectiveProfileAndBinding() throws Exception {
    report(token, "settings-b", "0.166.0");
    String entity = entityOf("settings-b");
    skipWindow();
    assertThat(getSettings(token, "settings-b", null).body()).contains("# profile Default\n");

    ApiResponse def =
        admin.put(
            "/api/v1/admin/host-agents/tokens/" + tokenId + "/default-profile",
            Map.of("profile_id", profileId));
    assertThat(def.status()).as(def.toString()).isEqualTo(200);
    skipWindow();
    HttpResponse<String> byToken = getSettings(token, "settings-b", null);
    assertThat(byToken.body()).contains("# profile web\n# version 2\n");
    assertThat(byToken.headers().firstValue("ETag")).contains("\"" + profileId + "-2\"");

    ApiResponse other =
        admin.post(
            "/api/v1/admin/host-agents/profiles",
            Map.of("name", "batch", "options", "--env batch"));
    String otherId = other.json().path("data").path("id").asString();
    ApiResponse assigned =
        admin.put(
            "/api/v1/admin/host-agents/profile-assignments",
            Map.of("entity_ids", List.of(entity), "profile_id", otherId));
    assertThat(assigned.status()).as(assigned.toString()).isEqualTo(200);
    assertThat(assigned.json().path("data").path("changed").asInt()).isEqualTo(1);
    skipWindow();
    assertThat(getSettings(token, "settings-b", null).body())
        .isEqualTo("# argos-host-settings 1\n# profile batch\n# version 1\n--env batch\n");

    // A profile in use is not deleted; without its host it is.
    assertThat(details(admin.delete("/api/v1/admin/host-agents/profiles/" + otherId)))
        .containsExactly("profile:in_use");
    admin.put(
        "/api/v1/admin/host-agents/profile-assignments",
        Map.of(
            "entity_ids", List.of(entity), "profile_id", HostSettingsService.DEFAULT_PROFILE_ID));
    assertThat(admin.delete("/api/v1/admin/host-agents/profiles/" + otherId).status())
        .isEqualTo(204);
    Map<String, Object> clear = new LinkedHashMap<>();
    clear.put("entity_ids", List.of(entity));
    clear.put("profile_id", null);
    assertThat(admin.put("/api/v1/admin/host-agents/profile-assignments", clear).status())
        .isEqualTo(200);
    skipWindow();
    assertThat(getSettings(token, "settings-b", null).body()).contains("# profile web\n");
    assertThat(AuditLog.rows(env, "HOST_AGENT_PROFILE_ASSIGNED")).hasSizeGreaterThanOrEqualTo(4);

    // settings-b reported through token: the other token may not read its settings.
    HttpResponse<String> foreign = getSettings(otherToken, "settings-b", null);
    assertThat(foreign.statusCode()).isEqualTo(403);
    assertThat(foreign.body()).contains("bound_to_other_token");

    // A token issued with a default profile hands it out at once.
    ApiResponse issued =
        admin.post(
            "/api/v1/admin/host-agents/tokens",
            Map.of("name", "it-settings-default", "default_profile_id", profileId));
    assertThat(issued.status()).as(issued.toString()).isEqualTo(201);
    String t = issued.json().path("data").path("token").asString();
    assertThat(getSettings(t, "settings-new", null).body()).contains("# profile web\n");
    JsonNode tokens = admin.get("/api/v1/admin/host-agents/tokens").json().path("data");
    boolean found = false;
    for (JsonNode n : tokens) {
      if (n.path("name").asString().equals("it-settings-default")) {
        assertThat(n.path("default_profile_id").asString()).isEqualTo(profileId);
        found = true;
      }
    }
    assertThat(found).isTrue();
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-794: POST /host-agent/settings/status (Bearer, no CSRF token, no cookie) is 204; the"
          + " host list and detail show profile, source, desired and applied version, sync state,"
          + " policy, agent version and outdated; a rejection is stored with its reason and"
          + " audited once an hour per host and version")
  void statusAndHostFields() throws Exception {
    report(token, "settings-c", "0.150.0");
    String entity = entityOf("settings-c");
    skipWindow();
    assertThat(getSettings(token, "settings-c", null).statusCode()).isEqualTo(200);
    String report =
        "host settings-c\nversion 2\nstate applied\nagent 0.150.0\nsync 0.2.0\nmode remote\n"
            + "policy logs=on,log_roots=/var/log:/opt,journald=on,process=on,http_check=on,"
            + "custom_metrics=off,caps=full\nos Amazon Linux 2023\n";
    // Without a Bearer header the POST is not exempt from the CSRF check (T-SV-790): 403 like any
    // other POST without a session; a Bearer that is not a host token is 401.
    assertThat(postStatus(null, report).statusCode()).isEqualTo(403);
    assertThat(postStatus("argos_h_" + "x".repeat(40), report).statusCode()).isEqualTo(401);
    HttpResponse<String> applied = postStatus(token, report);
    assertThat(applied.statusCode()).as(applied.body()).isEqualTo(204);
    assertThat(applied.headers().allValues("Set-Cookie")).isEmpty();
    assertThat(postStatus(token, "host settings-c\nversion x\nstate applied\n").statusCode())
        .isIn(400, 429);

    JsonNode row = hostRow("settings-c");
    assertThat(row.path("agent_version").asString()).isEqualTo("0.150.0");
    assertThat(row.path("agent_outdated").asBoolean()).isTrue();
    JsonNode s = row.path("settings");
    assertThat(s.path("profile_name").asString()).isEqualTo("web");
    assertThat(s.path("profile_source").asString()).isEqualTo("token");
    assertThat(s.path("desired_version").asInt()).isEqualTo(2);
    assertThat(s.path("applied_version").asInt()).isEqualTo(2);
    assertThat(s.path("sync_state").asString()).isEqualTo("applied");
    assertThat(s.path("mode").asString()).isEqualTo("remote");
    assertThat(s.path("policy").path("caps").asString()).isEqualTo("full");
    assertThat(s.path("policy").path("log_roots").asString()).isEqualTo("/var/log:/opt");
    JsonNode detail = admin.get("/api/v1/hosts/" + entity).json().path("data");
    assertThat(detail.toString()).contains("\"expected_version\":\"0.166.0\"");
    assertThat(detail.toString()).contains("\"agent_outdated\":true");

    // The profile moves to version 3; the host refuses it twice within the hour.
    admin.put(
        "/api/v1/admin/host-agents/profiles/" + profileId,
        Map.of(
            "options",
            "--env prod\n--top-processes 10\n--process nginx\n--log /data/app/*.json=app"));
    skipWindow();
    assertThat(getSettings(token, "settings-c", null).body()).contains("# version 3\n");
    skipWindow();
    assertThat(hostRow("settings-c").path("settings").path("sync_state").asString())
        .isEqualTo("pending");
    String rejected =
        "host settings-c\nversion 3\nstate rejected\nreason --log /data/app/*.json is outside"
            + " the local policy\nagent 0.150.0\nmode remote\n";
    assertThat(postStatus(token, rejected).statusCode()).isEqualTo(204);
    skipWindow();
    assertThat(postStatus(token, rejected).statusCode()).isEqualTo(204);
    JsonNode after = hostRow("settings-c").path("settings");
    assertThat(after.path("sync_state").asString()).isEqualTo("rejected");
    assertThat(after.path("applied_version").asInt()).isEqualTo(2);
    assertThat(after.path("reason").asString()).contains("outside the local policy");
    assertThat(
            rows(
                "SELECT state, applied_version, rejected_version, policy IS NOT NULL"
                    + " FROM argos.host_agent_sync WHERE host_name = ?",
                "settings-c"))
        .containsExactly(List.of("rejected", 2, 3, true));
    List<AuditLog.Row> audits =
        AuditLog.rows(env, "HOST_AGENT_SETTINGS_REJECTED").stream()
            .filter(a -> "settings-c".equals(a.targetId()))
            .toList();
    assertThat(audits).hasSize(1);
    assertThat(audits.get(0).result()).isEqualTo("rejected");
    assertThat(audits.get(0).after()).contains("\"version\": 3").contains("local policy");
    assertThat(AuditLog.all(env).toString()).doesNotContain(token);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-795: the settings version and mode the host's exports carry are stored per host"
          + " (observeReported, flushed every 10 s) and shown with its settings")
  void reported() {
    String entity = entityOf("settings-c");
    HostSettingsService service = server.bean(HostSettingsService.class);
    service.observeReported(Long.parseUnsignedLong(entity), "settings-c", "2", "remote");
    service.observeReported(Long.parseUnsignedLong(entity), "settings-c", "not a number", "x");
    service.flushReported();
    JsonNode s = hostRow("settings-c").path("settings");
    assertThat(s.path("reported_version").asInt()).isEqualTo(2);
    assertThat(s.path("reported_mode").asString()).isEqualTo("remote");
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-796: GET /hosts/{id}/log-sources joins the sources of the applied settings with the"
          + " files the host sent (ClickHouse logs): receiving, not_seen and unconfigured")
  void logSources() throws Exception {
    // settings-c applied version 2: shop logs, the nginx access log and the journal.
    String entity = entityOf("settings-c");
    long now = TimeUnit.MILLISECONDS.toNanos(CLOCK.millis());
    Resource.Builder res = Resource.newBuilder();
    host("settings-c").forEach((k, v) -> res.addAttributes(attr(k, v)));
    List<LogRecord> records =
        List.of(
            line(now, "shop", "/opt/shop/logs/app.log", "started"),
            line(now, "shop", "/opt/shop/logs/app.log", "ready"),
            line(now, "legacy", "/srv/legacy/out.log", "hello"));
    OtlpClient.LogResult r =
        otlp.exportLogs(
            token,
            ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(
                    ResourceLogs.newBuilder()
                        .setResource(res)
                        .addScopeLogs(ScopeLogs.newBuilder().addAllLogRecords(records)))
                .build());
    assertThat(r.accepted()).as(r.toString()).isTrue();
    JsonNode[] data = {null};
    Awaitility.await()
        .atMost(Duration.ofSeconds(45))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              data[0] = admin.get("/api/v1/hosts/" + entity + "/log-sources").json().path("data");
              return data[0].path("sources").toString().contains("/srv/legacy/out.log");
            });
    JsonNode d = data[0];
    assertThat(d.path("settings_version").asInt()).isEqualTo(2);
    Map<String, String> states = new LinkedHashMap<>();
    for (JsonNode s : d.path("sources")) {
      states.put(
          s.path("source").asString() + "/" + s.path("option").asString(),
          s.path("state").asString());
    }
    assertThat(states)
        .containsEntry("shop/log", "receiving")
        .containsEntry("nginx/nginx_access_log", "not_seen")
        .containsEntry("journald/journald", "not_seen")
        .containsEntry("legacy/unconfigured", "receiving");
    for (JsonNode s : d.path("sources")) {
      if (s.path("source").asString().equals("shop")) {
        assertThat(s.path("lines_1h").asLong()).isEqualTo(2);
        assertThat(s.path("files").get(0).path("file").asString())
            .isEqualTo("/opt/shop/logs/app.log");
      }
    }
    assertThat(admin.get("/api/v1/hosts/123/log-sources").status()).isIn(400, 404);
  }

  private static LogRecord line(long nanos, String source, String file, String body) {
    return LogRecord.newBuilder()
        .setObservedTimeUnixNano(nanos)
        .setBody(AnyValue.newBuilder().setStringValue(body))
        .addAttributes(attr("argos.source", source))
        .addAttributes(attr("log.file.path", file))
        .build();
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-797: the configuration generator in remote mode: --api-url and the policy flags, no"
          + " collection option (400 not_in_remote_mode), the profile's configuration with its"
          + " version; ec2=false is --ec2 off (C-345 (1)); a bad api_url is 400")
  void generator() {
    ApiResponse remote =
        admin.get(
            "/api/v1/admin/host-agents/config?server=argos.example:9100"
                + "&api_url=https://argos.example&profile_id="
                + profileId
                + "&allow_log_root=/srv/app&deny_remote=journald&ec2=false");
    assertThat(remote.status()).as(remote.toString()).isEqualTo(200);
    JsonNode c = remote.json().path("data");
    assertThat(c.path("mode").asString()).isEqualTo("remote");
    assertThat(c.path("install_command").asString())
        .contains("--api-url https://argos.example")
        .contains("--allow-log-root /srv/app")
        .contains("--deny-remote journald")
        .contains("--ec2 off")
        .doesNotContain("--env")
        .doesNotContain("--process");
    assertThat(c.path("config").asString())
        .contains("argos.settings.version")
        .contains("'3'")
        .contains("'remote'");
    ApiResponse mixed =
        admin.get(
            "/api/v1/admin/host-agents/config?server=a:9100&api_url=https://argos.example"
                + "&process=nginx");
    assertThat(mixed.status()).isEqualTo(400);
    assertThat(details(mixed)).containsExactly("process:not_in_remote_mode");
    assertThat(
            admin
                .get("/api/v1/admin/host-agents/config?server=a:9100&api_url=http://argos.example")
                .status())
        .isEqualTo(400);
    ApiResponse local = admin.get("/api/v1/admin/host-agents/config?server=a:9100&env=prod");
    assertThat(local.json().path("data").path("mode").asString()).isEqualTo("local");
    assertThat(local.json().path("data").path("install_command").asString())
        .contains("--env prod")
        .contains("--ec2 auto")
        .doesNotContain("--api-url");
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-788: the configuration generator takes telemetry_port in both modes: the command ends"
          + " with --telemetry-port <port> --package and the configuration scrapes and serves that"
          + " port; 8888 or none adds nothing; 1023, 4317, 4318 and 65536 are 400"
          + " telemetry_port:invalid, a non-number 400 telemetry_port:invalid_format")
  void generatorTelemetryPort() {
    ApiResponse local =
        admin.get("/api/v1/admin/host-agents/config?server=a:9100&env=prod&telemetry_port=18888");
    assertThat(local.status()).as(local.toString()).isEqualTo(200);
    JsonNode l = local.json().path("data");
    assertThat(l.path("mode").asString()).isEqualTo("local");
    assertThat(l.path("install_command").asString())
        .contains("--env prod")
        .endsWith(" --telemetry-port 18888 --package <otelcol-contrib rpm>");
    assertThat(l.path("config").asString())
        .contains("- targets: ['127.0.0.1:18888']")
        .contains("port: 18888")
        .doesNotContain("127.0.0.1:8888'")
        .doesNotContain("port: 8888")
        .doesNotContain("@TELEMETRY_PORT@");
    ApiResponse remote =
        admin.get(
            "/api/v1/admin/host-agents/config?server=a:9100&api_url=https://argos.example"
                + "&profile_id="
                + profileId
                + "&deny_remote=logs&telemetry_port=09888");
    assertThat(remote.status()).as(remote.toString()).isEqualTo(200);
    JsonNode r = remote.json().path("data");
    assertThat(r.path("mode").asString()).isEqualTo("remote");
    assertThat(r.path("install_command").asString())
        .contains("--api-url https://argos.example")
        .endsWith(" --deny-remote logs --telemetry-port 9888 --package <otelcol-contrib rpm>");
    assertThat(r.path("config").asString())
        .contains("'remote'")
        .contains("- targets: ['127.0.0.1:9888']")
        .contains("port: 9888")
        .doesNotContain("port: 8888");
    for (String same : List.of("&telemetry_port=8888", "")) {
      for (String mode : List.of("", "&api_url=https://argos.example")) {
        ApiResponse d = admin.get("/api/v1/admin/host-agents/config?server=a:9100" + mode + same);
        assertThat(d.status()).as(d.toString()).isEqualTo(200);
        assertThat(d.json().path("data").path("install_command").asString())
            .doesNotContain("--telemetry-port");
        assertThat(d.json().path("data").path("config").asString())
            .contains("- targets: ['127.0.0.1:8888']")
            .contains("port: 8888");
      }
    }
    for (String bad : List.of("1023", "4317", "4318", "65536", "-1")) {
      for (String mode : List.of("", "&api_url=https://argos.example")) {
        ApiResponse d =
            admin.get(
                "/api/v1/admin/host-agents/config?server=a:9100" + mode + "&telemetry_port=" + bad);
        assertThat(d.status()).as(bad + mode).isEqualTo(400);
        assertThat(details(d)).as(bad + mode).containsExactly("telemetry_port:invalid");
      }
    }
    ApiResponse word =
        admin.get("/api/v1/admin/host-agents/config?server=a:9100&telemetry_port=port");
    assertThat(word.status()).isEqualTo(400);
    assertThat(details(word)).containsExactly("telemetry_port:invalid_format");
  }
}
