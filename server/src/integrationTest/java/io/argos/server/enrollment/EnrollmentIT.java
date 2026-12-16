/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import static io.argos.server.testing.hostagent.OtlpRequests.gauge;
import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static io.argos.server.testing.hostagent.OtlpRequests.point;
import static io.argos.server.testing.hostagent.OtlpRequests.request;
import static io.argos.server.testing.hostagent.OtlpRequests.resource;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.hostagent.OtlpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/**
 * Enrollment codes of the one-command installation on the real server with PostgreSQL and
 * ClickHouse (docs/27 section 3.3.14, ADR-0011 C-346, SEC-147): administration, the exchange of
 * host and java codes, the host tokens it issues (teams, default profile, binding, OTLP intake),
 * the agent token envelope of java codes and its clearing, refusals and their counter, audit, the
 * files of the installation and the cleanup after 90 days.
 */
@Tag("integration")
@Tag("req:C-346")
@Tag("req:SEC-147")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EnrollmentIT {

  static final OffsetClock CLOCK = new OffsetClock();

  /** The flat-value rule of the exchange answer: no quote, backslash, white space or newline. */
  private static final Pattern FLAT = Pattern.compile("[^\"\\\\\\s]*");

  private static final String CODES = "/api/v1/admin/enrollment-codes";
  private static final String API_URL = "https://argos.example.test";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static OtlpClient otlp;
  private static UUID team;
  private static UUID profile;
  private static int javaApp;
  private static String hostCodeId;
  private static String hostCode;
  private static final List<String> HOST_TOKENS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-enrollment-it");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.auth.access-ttl", "6h");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    operator = login(users.create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, "c346-team");
    profile = UUID.randomUUID();
    sql(
        "INSERT INTO argos.host_agent_profiles (id, name, options) VALUES (?, ?, '')",
        profile,
        "c346-profile");
    try (Connection c = env.connect(PgAccount.APP)) {
      javaApp = AgentTokens.ensureApp(c, "c346-java-app", "prod");
    }
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());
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

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    ApiResponse r = c.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return c;
  }

  private static void sql(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static List<String> column(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<String> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
      return out;
    }
  }

  private static Map<String, Object> hostCodeBody(String name, int maxUses) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("kind", "host");
    b.put("name", name);
    b.put("teams", List.of(team.toString()));
    b.put("profile_id", profile.toString());
    b.put("max_uses", maxUses);
    b.put("api_url", API_URL);
    return b;
  }

  private static JsonNode create(Map<String, Object> body) {
    ApiResponse r = admin.post(CODES, body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data");
  }

  private static ApiResponse enroll(String code, String kind, String hostName) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("code", code);
    b.put("kind", kind);
    if (hostName != null) {
      b.put("host_name", hostName);
    }
    b.put("os", "rocky9.5");
    b.put("arch", "amd64");
    if ("host".equals(kind)) {
      b.put("package", "rpm");
    }
    return server.client().csrf(false).post("/api/v1/enroll", b);
  }

  private static ExportMetricsServiceRequest uptime(String hostName) {
    Instant now = Instant.now();
    return request(
        resource(
            host(hostName), List.of(gauge("system.uptime", point(now.minusSeconds(60), now, 5)))));
  }

  private static String sha256(String text) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-900 V054: enrollment_codes and enrollment_uses with grants (argos_app DML, argos_backup"
          + " SELECT), the code only as SHA-256 and a 12-character prefix, and kind constraints")
  void schema() throws Exception {
    for (String t : List.of("enrollment_codes", "enrollment_uses")) {
      assertThat(
              column(
                  "SELECT has_table_privilege('argos_app', 'argos."
                      + t
                      + "', 'SELECT,INSERT,UPDATE,DELETE') AND has_table_privilege('argos_backup',"
                      + " 'argos."
                      + t
                      + "', 'SELECT') AND NOT has_table_privilege('argos_backup', 'argos."
                      + t
                      + "', 'INSERT')"))
          .as(t + " grants")
          .containsExactly("t");
    }
    assertThat(
            column(
                "SELECT column_name FROM information_schema.columns WHERE table_name ="
                    + " 'enrollment_codes' ORDER BY ordinal_position"))
        .contains("code_hash", "code_prefix", "app_token_enc")
        .doesNotContain("code", "token");
    // a host code with an application, or a java code with a team, is refused by the schema
    boolean refused = false;
    try {
      sql(
          "INSERT INTO argos.enrollment_codes (id, kind, name, code_hash, code_prefix, app_id,"
              + " max_uses, expires_at) VALUES (?, 'host', 'x', ?, 'argos_e_AAAA', ?, 1, now())",
          UUID.randomUUID(),
          "0".repeat(64),
          javaApp);
    } catch (java.sql.SQLException e) {
      refused = true;
    }
    assertThat(refused).isTrue();
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-902 creation: administrators only (operator 403); defaults 50 uses and 24 hours;"
          + " invalid name, uses, expiry, team, profile, kind, api_url and run_as_user are 400 with"
          + " the field; the code is in the 201 answer once with both install commands")
  void create() throws Exception {
    assertThat(operator.post(CODES, hostCodeBody("op", 1)).status()).isEqualTo(403);
    Map<String, Object> minimal = new LinkedHashMap<>();
    minimal.put("kind", "host");
    minimal.put("name", "defaults");
    minimal.put("api_url", API_URL + "/");
    JsonNode d = create(minimal);
    Instant created = Instant.parse(d.path("enrollment").path("created_at").asString());
    Instant expires = Instant.parse(d.path("enrollment").path("expires_at").asString());
    assertThat(Duration.between(created, expires)).isEqualTo(Duration.ofHours(24));
    assertThat(d.path("enrollment").path("max_uses").asInt()).isEqualTo(50);
    assertThat(d.path("enrollment").path("state").asString()).isEqualTo("active");
    String code = d.path("code").asString();
    assertThat(code).matches("argos_e_[A-Z2-7]{32}");
    assertThat(d.path("enrollment").path("code_prefix").asString())
        .isEqualTo(code.substring(0, 12));
    assertThat(d.path("install_command").asString())
        .isEqualTo(
            "curl -fsSL "
                + API_URL
                + "/install/host.sh | sudo sh -s -- --url "
                + API_URL
                + " --code "
                + code);
    assertThat(d.path("install_command_private_ca").asString())
        .contains("--cacert /path/to/argos-ca.pem")
        .endsWith(" --code " + code + " --ca-file /path/to/argos-ca.pem");
    assertThat(
            column(
                "SELECT code_hash FROM argos.enrollment_codes WHERE code_prefix = ?",
                code.substring(0, 12)))
        .containsExactly(sha256(code));

    Object[][] bad = {
      {"name", "", "name"},
      {"name", "x".repeat(65), "name"},
      {"max_uses", 0, "max_uses"},
      {"max_uses", 1001, "max_uses"},
      {"expires_in_hours", 0, "expires_in_hours"},
      {"expires_in_hours", 169, "expires_in_hours"},
      {"teams", List.of(UUID.randomUUID().toString()), "teams"},
      {"profile_id", UUID.randomUUID().toString(), "profile_id"},
      {"kind", "agent", "kind"},
      {"api_url", "http://argos.example.test", "api_url"},
      {"api_url", "https://argos.example.test/$(id)", "api_url"},
      {"app_id", javaApp, "app_id"},
      {"run_as_user", "tomcat", "run_as_user"},
    };
    for (Object[] b : bad) {
      Map<String, Object> body = hostCodeBody("bad", 1);
      body.put((String) b[0], b[1]);
      ApiResponse r = admin.post(CODES, body);
      assertThat(r.status()).as(b[0] + "=" + b[1] + ": " + r).isEqualTo(400);
      assertThat(r.body()).as(b[0] + "=" + b[1]).contains("\"field\":\"" + b[2] + "\"");
    }
    List<String> teamsOfOne = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      teamsOfOne.add(UUID.randomUUID().toString());
    }
    Map<String, Object> tooMany = hostCodeBody("too-many", 1);
    tooMany.put("teams", teamsOfOne);
    assertThat(admin.post(CODES, tooMany).body()).contains("too_many");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-907 a host code enrolls two host names: two different host tokens named <code>/<host>"
          + " with the code's team and default profile; OTLP metrics of each host are accepted with"
          + " its own token and bind the host to it; uses and ENROLLMENT_USED rows per exchange")
  void hostEnrollment() throws Exception {
    JsonNode d = create(hostCodeBody("rack-a", 5));
    hostCodeId = d.path("enrollment").path("id").asString();
    hostCode = d.path("code").asString();
    for (String h : List.of("c346-web-1.example.test", "C346-WEB-2.example.test")) {
      ApiResponse r = enroll(hostCode, "host", h);
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      JsonNode e = r.json().path("data");
      assertThat(e.path("kind").asString()).isEqualTo("host");
      assertThat(e.path("token").asString()).matches("argos_h_[A-Za-z0-9_-]{43}");
      assertThat(e.path("collector_address").asString()).matches("[A-Za-z0-9.-]+:[0-9]+");
      assertThat(e.path("collector_tls").asBoolean()).isTrue();
      assertThat(e.path("collector_server_name").asString()).isEmpty();
      assertThat(e.path("bound_to_other_token").asBoolean()).isFalse();
      assertThat(e.path("host_agent_tarball_sha256").asString()).matches("[0-9a-f]{64}");
      assertThat(e.path("otelcol_version").asString()).matches("[0-9]+\\.[0-9]+\\.[0-9]+");
      assertThat(e.path("package_file").asString())
          .isEqualTo(
              "otelcol-contrib_" + e.path("otelcol_version").asString() + "_linux_amd64.rpm");
      assertThat(e.path("package_sha256").asString()).matches("[0-9a-f]{64}");
      assertThat(e.path("package_on_server").asBoolean()).as("no download dir").isFalse();
      assertThat(e.has("app")).as("no java fields").isFalse();
      HOST_TOKENS.add(e.path("token").asString());
    }
    assertThat(HOST_TOKENS.get(0)).isNotEqualTo(HOST_TOKENS.get(1));
    List<String> names =
        column(
            "SELECT name FROM argos.host_tokens WHERE name LIKE 'rack-a/%' AND default_profile_id"
                + " = ? ORDER BY name",
            profile);
    assertThat(names)
        .containsExactly("rack-a/c346-web-1.example.test", "rack-a/c346-web-2.example.test");
    assertThat(
            column(
                "SELECT count(*) FROM argos.host_token_teams tt JOIN argos.host_tokens t ON t.id ="
                    + " tt.token_id WHERE t.name LIKE 'rack-a/%' AND tt.team_id = ?",
                team))
        .containsExactly("2");
    for (int i = 0; i < 2; i++) {
      String h = i == 0 ? "c346-web-1.example.test" : "c346-web-2.example.test";
      assertThat(otlp.export(HOST_TOKENS.get(i), uptime(h)).accepted()).as(h).isTrue();
      String expected =
          column(
                  "SELECT id::text FROM argos.host_tokens WHERE token_hash = ?",
                  sha256(HOST_TOKENS.get(i)))
              .get(0);
      Awaitility.await()
          .atMost(15, TimeUnit.SECONDS)
          .untilAsserted(
              () ->
                  assertThat(
                          column(
                              "SELECT token_id::text FROM argos.host_agents WHERE host_name = ?",
                              h))
                      .containsExactly(expected));
    }
    ApiResponse uses = admin.get(CODES + "/" + hostCodeId + "/uses");
    assertThat(uses.status()).isEqualTo(200);
    assertThat(uses.json().path("data")).hasSize(2);
    assertThat(uses.json().path("data").get(0).path("host_name").asString())
        .isEqualTo("c346-web-2.example.test");
    assertThat(uses.json().path("data").get(0).path("result").asString()).isEqualTo("issued");
    assertThat(uses.json().path("data").get(0).path("arch").asString()).isEqualTo("amd64");
    assertThat(uses.json().path("data").get(0).path("entity_id").asString()).matches("[0-9]{1,20}");
    assertThat(AuditLog.rows(env, "ENROLLMENT_USED")).hasSizeGreaterThanOrEqualTo(2);
    assertThat(AuditLog.rows(env, "ENROLLMENT_CODE_CREATED")).isNotEmpty();
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-908 a host name bound to another token gets a new token flagged bound_to_other_token;"
          + " its reports are refused until an administrator rebinds the host (no automatic rebind)")
  void boundToOtherToken() throws Exception {
    ApiResponse r = enroll(hostCode, "host", "c346-web-1.example.test");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode e = r.json().path("data");
    assertThat(e.path("bound_to_other_token").asBoolean()).isTrue();
    OtlpClient.Result result =
        otlp.export(e.path("token").asString(), uptime("c346-web-1.example.test"));
    assertThat(result.rejectedDataPoints()).isPositive();
    assertThat(
            column(
                "SELECT result FROM argos.enrollment_uses WHERE code_id = ?::uuid ORDER BY used_at"
                    + " DESC LIMIT 1",
                hostCodeId))
        .containsExactly("bound_to_other_token");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-915 the exchange answer: one JSON line whose values have no quote, backslash, white"
          + " space or newline; Cache-Control no-store; no Set-Cookie; no CSRF token or session"
          + " needed; a cross-site request works the same (the code authenticates it)")
  void answerFormat() throws Exception {
    ApiResponse r =
        server
            .client()
            .crossSite()
            .post(
                "/api/v1/enroll",
                Map.of(
                    "code", hostCode,
                    "kind", "host",
                    "host_name", "c346-web-3.example.test",
                    "arch", "arm64",
                    "package", "tar.gz"));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    assertThat(r.body()).doesNotContain("\n");
    assertThat(r.header("Cache-Control"))
        .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
    assertThat(r.setCookies()).isEmpty();
    r.json()
        .path("data")
        .properties()
        .forEach(f -> assertThat(f.getValue().asString()).as(f.getKey()).matches(FLAT));
    assertThat(r.json().path("data").path("package_file").asString())
        .endsWith("_linux_arm64.tar.gz");
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-909 refusals: an unknown, malformed, used-up or revoked code is 401 enroll_code_invalid"
          + " with the reason; a java code at the host bootstrap is 400 enroll_kind_mismatch and"
          + " uses nothing; a revoked code's tokens stay valid; malformed requests are 400")
  void refusals() throws Exception {
    JsonNode one = create(hostCodeBody("single", 1));
    String single = one.path("code").asString();
    assertThat(enroll(single, "host", "c346-single.example.test").status()).isEqualTo(200);
    ApiResponse exhausted = enroll(single, "host", "c346-single-2.example.test");
    assertThat(exhausted.status()).isEqualTo(401);
    assertThat(exhausted.errorCode()).contains("enroll_code_invalid");
    assertThat(exhausted.body()).contains("exhausted");

    ApiResponse unknown = enroll("argos_e_" + "A".repeat(32), "host", "x.example.test");
    assertThat(unknown.status()).isEqualTo(401);
    assertThat(unknown.body()).contains("unknown");
    assertThat(enroll("not-a-code", "host", "x.example.test").body()).contains("unknown");

    ApiResponse mismatch = enroll(hostCode, "java", null);
    assertThat(mismatch.status()).isEqualTo(400);
    assertThat(mismatch.errorCode()).contains("enroll_kind_mismatch");

    for (Map<String, Object> badBody :
        List.<Map<String, Object>>of(
            Map.of("code", hostCode, "kind", "host", "arch", "amd64", "package", "rpm"),
            Map.of(
                "code",
                hostCode,
                "kind",
                "host",
                "host_name",
                "a b",
                "arch",
                "amd64",
                "package",
                "rpm"),
            Map.of(
                "code",
                hostCode,
                "kind",
                "host",
                "host_name",
                "h",
                "arch",
                "x86",
                "package",
                "rpm"),
            Map.of(
                "code",
                hostCode,
                "kind",
                "host",
                "host_name",
                "h",
                "arch",
                "amd64",
                "package",
                "deb"),
            Map.of(
                "code",
                hostCode,
                "kind",
                "host",
                "host_name",
                "h",
                "arch",
                "amd64",
                "package",
                "rpm",
                "os",
                "a\"b"))) {
      ApiResponse r = server.client().post("/api/v1/enroll", badBody);
      assertThat(r.status()).as(badBody.toString()).isEqualTo(400);
      assertThat(r.errorCode()).contains("invalid_request");
    }
    assertThat(
            column("SELECT uses::text FROM argos.enrollment_codes WHERE id = ?::uuid", hostCodeId))
        .as("refused and malformed exchanges use nothing")
        .containsExactly("4");

    ApiResponse revoked = admin.delete(CODES + "/" + hostCodeId);
    assertThat(revoked.status()).as(revoked.toString()).isEqualTo(200);
    assertThat(revoked.json().path("data").path("state").asString()).isEqualTo("revoked");
    ApiResponse after = enroll(hostCode, "host", "c346-web-9.example.test");
    assertThat(after.status()).isEqualTo(401);
    assertThat(after.body()).contains("revoked");
    assertThat(otlp.export(HOST_TOKENS.get(1), uptime("c346-web-2.example.test")).accepted())
        .as("issued tokens stay valid")
        .isTrue();
    assertThat(AuditLog.rows(env, "ENROLLMENT_CODE_REVOKED")).hasSize(1);
    assertThat(AuditLog.rows(env, "ENROLLMENT_REFUSED"))
        .extracting(AuditLog.Row::reason)
        .contains("exhausted", "unknown", "kind_mismatch", "revoked");
    // one row per address and reason within the hour
    long unknownRows =
        AuditLog.rows(env, "ENROLLMENT_REFUSED").stream()
            .filter(row -> "unknown".equals(row.reason()))
            .count();
    assertThat(unknownRows).isEqualTo(1);
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-910 a java code issues one agent token at creation (counted for the application), keeps"
          + " it as a master key envelope while active and returns it on every exchange with the"
          + " agent download facts; the envelope is cleared once the code is used up")
  void javaEnrollment() throws Exception {
    int before =
        Integer.parseInt(
            column(
                    "SELECT count(*) FROM argos.agent_tokens WHERE app_id = ? AND status ="
                        + " 'ACTIVE'",
                    javaApp)
                .get(0));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("kind", "java");
    body.put("name", "tomcat-farm");
    body.put("app_id", javaApp);
    body.put("max_uses", 2);
    body.put("api_url", API_URL);
    body.put("run_as_user", "tomcat");
    JsonNode d = create(body);
    String id = d.path("enrollment").path("id").asString();
    String code = d.path("code").asString();
    assertThat(d.path("install_command").asString())
        .isEqualTo(
            "curl -fsSL "
                + API_URL
                + "/install/java.sh | sudo sh -s -- --url "
                + API_URL
                + " --code "
                + code
                + " --user tomcat");
    assertThat(d.path("enrollment").path("env").asString()).isEqualTo("prod");
    assertThat(
            column(
                "SELECT count(*) FROM argos.agent_tokens WHERE app_id = ? AND status = 'ACTIVE'",
                javaApp))
        .containsExactly(Integer.toString(before + 1));
    assertThat(
            column(
                    "SELECT convert_from(app_token_enc, 'UTF8') FROM argos.enrollment_codes WHERE id = ?::uuid",
                    id)
                .get(0))
        .startsWith("v1:");

    ApiResponse first = enroll(code, "java", "app-1.example.test");
    assertThat(first.status()).as(first.toString()).isEqualTo(200);
    JsonNode e = first.json().path("data");
    String token = e.path("token").asString();
    assertThat(token).matches("argos_[A-Za-z0-9_-]{43}");
    assertThat(
            column(
                "SELECT token_hash FROM argos.agent_tokens WHERE id = ?::uuid",
                d.path("enrollment").path("app_token_id").asString()))
        .containsExactly(sha256(token));
    assertThat(e.path("app").asString()).isEqualTo("c346-java-app");
    assertThat(e.path("env").asString()).isEqualTo("prod");
    assertThat(e.path("agent_tarball_sha256").asString()).matches("[0-9a-f]{64}");
    assertThat(e.path("agent_jar_sha256").asString()).matches("[0-9a-f]{64}");
    assertThat(e.path("agent_version").asString()).isNotBlank();
    assertThat(e.has("package_file")).isFalse();
    e.properties().forEach(f -> assertThat(f.getValue().asString()).as(f.getKey()).matches(FLAT));

    ApiResponse second = enroll(code, "java", null);
    assertThat(second.json().path("data").path("token").asString()).isEqualTo(token);
    assertThat(
            column(
                "SELECT app_token_enc IS NULL FROM argos.enrollment_codes WHERE id = ?::uuid", id))
        .as("used up: cleared at once")
        .containsExactly("t");
    assertThat(enroll(code, "java", null).body()).contains("exhausted");
    assertThat(
            column(
                "SELECT count(*) FROM argos.agent_tokens WHERE app_id = ? AND status = 'ACTIVE'",
                javaApp))
        .as("the token stays valid")
        .containsExactly(Integer.toString(before + 1));
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-911 a java code needs an application whose name install.sh accepts, and the"
          + " application's 5 active agent tokens refuse a new code with 409 token_limit")
  void tokenLimit() throws Exception {
    int full;
    try (Connection c = env.connect(PgAccount.APP)) {
      full = AgentTokens.ensureApp(c, "c346-full-app", "prod");
      for (int i = 0; i < 5; i++) {
        AgentTokens.issue(c, full);
      }
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("kind", "java");
    body.put("name", "full");
    body.put("app_id", full);
    body.put("api_url", API_URL);
    ApiResponse r = admin.post(CODES, body);
    assertThat(r.status()).as(r.toString()).isEqualTo(409);
    assertThat(r.errorCode()).contains("token_limit");
    body.put("app_id", 999_999);
    assertThat(admin.post(CODES, body).status()).isEqualTo(400);
    body.put("app_id", javaApp);
    body.put("teams", List.of(team.toString()));
    assertThat(admin.post(CODES, body).status()).isEqualTo(400);
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-905 the list: newest first, ?kind= filters, state active / exhausted / revoked /"
          + " expired, never the code; T-SV-904 at most 100 active codes (409 invalid_state)")
  void listAndLimit() throws Exception {
    // one active code of its own; the exhausted and revoked ones come from the earlier tests
    create(hostCodeBody("list-active", 5));
    ApiResponse all = admin.get(CODES);
    assertThat(all.status()).isEqualTo(200);
    assertThat(all.body()).doesNotContain(hostCode);
    List<String> states = new ArrayList<>();
    all.json().path("data").forEach(n -> states.add(n.path("state").asString()));
    assertThat(states).contains("active", "exhausted", "revoked");
    ApiResponse java = admin.get(CODES + "?kind=java");
    java.json().path("data").forEach(n -> assertThat(n.path("kind").asString()).isEqualTo("java"));
    assertThat(admin.get(CODES + "?kind=other").status()).isEqualTo(400);
    assertThat(operator.get(CODES).status()).isEqualTo(403);

    int active =
        Integer.parseInt(
            column(
                    "SELECT count(*) FROM argos.enrollment_codes WHERE revoked_at IS NULL AND"
                        + " expires_at > now() AND uses < max_uses")
                .get(0));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("kind", "host");
    body.put("name", "bulk");
    body.put("api_url", API_URL);
    for (int i = active; i < 100; i++) {
      assertThat(admin.post(CODES, body).status()).isEqualTo(201);
    }
    ApiResponse over = admin.post(CODES, body);
    assertThat(over.status()).isEqualTo(409);
    assertThat(over.body()).contains("active_limit");
    sql("UPDATE argos.enrollment_codes SET revoked_at = now() WHERE name = 'bulk'");
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-916 the installation files over HTTP without sign-in: /install/host.sh and"
          + " /install/java.sh are the staged bootstraps, the bundle's SHA-256 equals the"
          + " exchange answer and GET /api/v1/about host_agent_download; other paths are 404, never"
          + " the UI page; POST is refused")
  void files() throws Exception {
    ApiTestClient anonymous = server.client();
    ApiTestClient.BinaryResponse host = anonymous.getBinary("/install/host.sh");
    assertThat(host.status()).isEqualTo(200);
    assertThat(new String(host.body(), StandardCharsets.UTF_8)).startsWith("#!");
    assertThat(anonymous.getBinary("/install/java.sh").status()).isEqualTo(200);
    ApiTestClient.BinaryResponse bundle = anonymous.getBinary("/downloads/argos-host-agent.tar.gz");
    assertThat(bundle.status()).isEqualTo(200);
    String sha =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bundle.body()));
    JsonNode about = admin.get("/api/v1/about").json().path("data").path("host_agent_download");
    assertThat(about.path("tarball_sha256").asString()).isEqualTo(sha);
    assertThat(about.path("otelcol_version").asString()).matches("[0-9]+\\.[0-9]+\\.[0-9]+");
    for (String path :
        List.of(
            "/install/other.sh",
            "/install",
            "/install/host",
            "/downloads/host-agent/otelcol-contrib_0.166.0_linux_amd64.rpm",
            "/downloads/host-agent/evil.sh")) {
      ApiTestClient.BinaryResponse r = anonymous.getBinary(path);
      assertThat(r.status()).as(path).isEqualTo(404);
      assertThat(new String(r.body(), StandardCharsets.UTF_8)).as(path).doesNotContain("<html");
    }
    assertThat(anonymous.csrf(false).post("/install/host.sh", Map.of()).status()).isIn(403, 405);
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-913 10 refused exchanges within a minute block the address for 10 minutes: even a"
          + " valid code is 429 with Retry-After; the address is free again after 10 minutes")
  void rateLimit() throws Exception {
    // the refusals of the earlier tests leave the one-minute window
    CLOCK.jumpTo(CLOCK.instant().plus(Duration.ofMinutes(2)));
    JsonNode d = create(hostCodeBody("after-block", 5));
    String valid = d.path("code").asString();
    for (int i = 0; i < 10; i++) {
      assertThat(enroll("argos_e_" + "B".repeat(32), "host", "x.example.test").status())
          .isEqualTo(401);
    }
    ApiResponse blocked = enroll(valid, "host", "c346-after.example.test");
    assertThat(blocked.status()).isEqualTo(429);
    assertThat(blocked.header("Retry-After")).isPresent();
    assertThat(AuditLog.rows(env, "ENROLLMENT_REFUSED"))
        .extracting(AuditLog.Row::reason)
        .contains("blocked");
    CLOCK.jumpTo(CLOCK.instant().plus(Duration.ofMinutes(11)));
    assertThat(enroll(valid, "host", "c346-after.example.test").status()).isEqualTo(200);
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-912 an expired java code's envelope is cleared by the next read (and the job), the"
          + " exchange is 401 expired; T-SV-920 codes that ended more than 90 days ago are deleted"
          + " with their uses")
  void expiryAndCleanup() throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("kind", "java");
    body.put("name", "short");
    body.put("app_id", javaApp);
    body.put("expires_in_hours", 1);
    body.put("api_url", API_URL);
    JsonNode d = create(body);
    String id = d.path("enrollment").path("id").asString();
    String code = d.path("code").asString();
    assertThat(
            column(
                "SELECT app_token_enc IS NOT NULL FROM argos.enrollment_codes WHERE id = ?::uuid",
                id))
        .containsExactly("t");
    CLOCK.jumpTo(CLOCK.instant().plus(Duration.ofHours(2)));
    assertThat(admin.get(CODES + "?kind=java").status()).isEqualTo(200);
    assertThat(
            column(
                "SELECT app_token_enc IS NULL FROM argos.enrollment_codes WHERE id = ?::uuid", id))
        .containsExactly("t");
    ApiResponse r = enroll(code, "java", null);
    assertThat(r.status()).isEqualTo(401);
    assertThat(r.body()).contains("expired");

    EnrollmentService service = server.bean(EnrollmentService.class);
    int beforeCodes =
        Integer.parseInt(column("SELECT count(*) FROM argos.enrollment_codes").get(0));
    assertThat(service.deleteEnded()).as("nothing ended 90 days ago yet").isZero();
    CLOCK.jumpTo(CLOCK.instant().plus(Duration.ofDays(91)));
    assertThat(service.deleteEnded()).isEqualTo(beforeCodes);
    assertThat(column("SELECT count(*) FROM argos.enrollment_uses")).containsExactly("0");
  }

  /**
   * A clock at the real time plus an offset that only grows: time keeps running, and {@link
   * #jumpTo} skips idle time.
   */
  static final class OffsetClock extends Clock {
    private final AtomicLong offsetMillis = new AtomicLong();

    void jumpTo(Instant target) {
      long ahead = target.toEpochMilli() - millis();
      if (ahead > 0) {
        offsetMillis.addAndGet(ahead);
      }
    }

    Consumer<SpringApplication> installer() {
      return app ->
          app.addInitializers(
              (ConfigurableApplicationContext context) ->
                  context.getBeanFactory().registerSingleton("testClock", this));
    }

    @Override
    public long millis() {
      return System.currentTimeMillis() + offsetMillis.get();
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis());
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
