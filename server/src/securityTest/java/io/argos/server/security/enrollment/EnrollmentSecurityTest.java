/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.servertest.security.HeaderAuthentication;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * SEC-147 for the enrollment codes of the one-command installation (docs/27 section 3.3.14,
 * ADR-0011 C-346): codes and the tokens they hand out are in no PostgreSQL column, audit row or log
 * line in plain text; the exchange takes no session and answers {@code no-store}; the
 * administration needs an administrator session with its CSRF token; refusals from one address are
 * blocked; the installation file endpoints serve their four paths and nothing else. The real server
 * and filters: a real login session where the session itself is the subject, otherwise the suite's
 * role header identities, the administrator one backed by a real {@code users} row (codes and agent
 * tokens reference their creator).
 */
@Tag("req:SEC-147")
@Tag("req:C-346")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EnrollmentSecurityTest {

  private static final String CODES = "/api/v1/admin/enrollment-codes";
  private static final String ENROLL = "/api/v1/enroll";
  private static final String API_URL = "https://argos.example.test";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static Path downloads;
  private static int app;
  private static TestUsers.TestUser administrator;

  /** Every code and token this test saw: none may be stored or logged in plain text. */
  private static final List<String> SECRETS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Path dir = Files.createTempDirectory("argos-enrollment-security");
    TestMasterKey key = TestMasterKey.create(dir);
    downloads = Files.createDirectories(dir.resolve("host-agent"));
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.downloads.host-agent-dir", downloads.toString());
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = SecuritySuiteAccess.start(p);
    try (Connection c = env.connect(PgAccount.APP)) {
      app = AgentTokens.ensureApp(c, "sec147-app", "prod");
    }
    administrator = new TestUsers(env).create(Role.ADMIN);
  }

  @AfterAll
  static void stop() throws Exception {
    if (server != null) {
      server.close();
    }
    String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
    for (String s : SECRETS) {
      assertThat(log).as("server log").doesNotContain(s);
      assertThat(log).as("server log").doesNotContain(s.substring(12));
    }
  }

  /** The suite's administrator header identity, as the real administrator row. */
  private static ApiTestClient admin() {
    return SecuritySuiteAccess.client(server, "admin")
        .header(HeaderAuthentication.USER_HEADER, administrator.id().toString());
  }

  /** A real login session of the administrator (no header identity). */
  private static ApiTestClient adminSession() {
    ApiTestClient client = server.client();
    ApiResponse login = client.login(administrator.username(), administrator.password());
    assertThat(login.status()).as(login.toString()).isEqualTo(200);
    return client;
  }

  private static Map<String, Object> body(String kind) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("kind", kind);
    b.put("name", "sec147-" + kind);
    b.put("api_url", API_URL);
    if ("java".equals(kind)) {
      b.put("app_id", app);
      b.put("run_as_user", "tomcat");
    }
    return b;
  }

  private static String create(String kind) {
    ApiResponse r = admin().post(CODES, body(kind));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    assertThat(r.header("Cache-Control"))
        .as("the code is in the answer once: never cached")
        .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
    String code = r.json().path("data").path("code").asString();
    SECRETS.add(code);
    return code;
  }

  private static ApiResponse enroll(ApiTestClient client, String code, String kind, String host) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("code", code);
    b.put("kind", kind);
    b.put("host_name", host);
    b.put("arch", "amd64");
    if ("host".equals(kind)) {
      b.put("package", "rpm");
    }
    return client.post(ENROLL, b);
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-147a codes and tokens are stored only as SHA-256 and master key envelopes: a"
          + " pg_dump of the database and the audit rows have no code, host token or agent token"
          + " in plain text; T-SEC-147b nor has the server log (checked at the end)")
  void storedOnlyHashed() throws Exception {
    String host = create("host");
    String java = create("java");
    ApiTestClient anonymous = SecuritySuiteAccess.client(server, null);
    for (String h : List.of("sec147-a.example.test", "sec147-b.example.test")) {
      ApiResponse r = enroll(anonymous, host, "host", h);
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      SECRETS.add(r.json().path("data").path("token").asString());
    }
    ApiResponse j = enroll(anonymous, java, "java", "sec147-j.example.test");
    assertThat(j.status()).as(j.toString()).isEqualTo(200);
    SECRETS.add(j.json().path("data").path("token").asString());

    String dump = pgDump();
    for (String s : SECRETS) {
      assertThat(dump).as("pg_dump").doesNotContain(s);
      assertThat(dump).as("pg_dump without the prefix").doesNotContain(s.substring(12));
    }
    assertThat(dump).as("the display prefix is stored").contains(host.substring(0, 12));
    for (AuditLog.Row row : AuditLog.all(env)) {
      for (String s : SECRETS) {
        assertThat(String.valueOf(row.after()) + row.before() + row.targetId() + row.targetName())
            .as(row.action())
            .doesNotContain(s.substring(12));
      }
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-147c the exchange takes no session: no Set-Cookie, Cache-Control no-store, a"
          + " cross-site request without CSRF token works and a session cookie gives nothing more;"
          + " the administration needs an administrator session and its CSRF token")
  void sessionAndCsrf() {
    String code = create("host");
    ApiTestClient cross = SecuritySuiteAccess.client(server, null).csrf(false).crossSite();
    ApiResponse r = enroll(cross, code, "host", "sec147-c.example.test");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    SECRETS.add(r.json().path("data").path("token").asString());
    assertThat(r.setCookies()).isEmpty();
    assertThat(r.header("Cache-Control"))
        .hasValueSatisfying(v -> assertThat(v).contains("no-store"));
    assertThat(r.header("X-Content-Type-Options")).contains("nosniff");

    ApiTestClient withSession = adminSession();
    ApiResponse s = enroll(withSession, "argos_e_" + "C".repeat(32), "host", "x.example.test");
    assertThat(s.status()).as("a session is no code").isEqualTo(401);
    assertThat(s.setCookies()).as("the exchange touches no session").isEmpty();
    ApiResponse sessionCreate = withSession.post(CODES, body("host"));
    assertThat(sessionCreate.status())
        .as("a real administrator session with its CSRF token")
        .isEqualTo(201);
    SECRETS.add(sessionCreate.json().path("data").path("code").asString());
    ApiResponse sessionNoCsrf = adminSession().csrf(false).post(CODES, body("host"));
    assertThat(sessionNoCsrf.status())
        .as("a real administrator session without the CSRF token")
        .isEqualTo(403);

    ApiTestClient anonymous = SecuritySuiteAccess.client(server, null);
    assertThat(anonymous.get(CODES).status()).isEqualTo(401);
    assertThat(anonymous.post(CODES, body("host")).status()).isEqualTo(401);
    assertThat(SecuritySuiteAccess.client(server, "operator").get(CODES).status()).isEqualTo(403);
    assertThat(SecuritySuiteAccess.client(server, "viewer").post(CODES, body("host")).status())
        .isEqualTo(403);
    ApiResponse noCsrf = admin().csrf(false).post(CODES, body("host"));
    assertThat(noCsrf.status()).as("administration without the CSRF token").isEqualTo(403);
    ApiResponse crossAdmin = admin().crossSite().post(CODES, body("host"));
    assertThat(crossAdmin.status()).as("cross-site administration").isEqualTo(403);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-147d 10 refused exchanges within a minute block the address for 10 minutes (429"
          + " with Retry-After) even with a valid code; the refusal is audited once per address"
          + " and reason, with the code prefix only")
  void refusalsBlocked() {
    SecuritySuiteAccess.resetLimits(server);
    String valid = create("host");
    ApiTestClient anonymous = SecuritySuiteAccess.client(server, null);
    for (int i = 0; i < 10; i++) {
      assertThat(enroll(anonymous, "argos_e_" + "D".repeat(32), "host", "x.example.test").status())
          .isIn(401, 429);
    }
    ApiResponse blocked = enroll(anonymous, valid, "host", "sec147-d.example.test");
    assertThat(blocked.status()).isEqualTo(429);
    assertThat(blocked.errorCode()).contains("rate_limited");
    assertThat(blocked.header("Retry-After")).isPresent();
    assertThat(blocked.body()).doesNotContain(valid);
    List<AuditLog.Row> refused = AuditLog.rows(env, "ENROLLMENT_REFUSED");
    assertThat(refused).isNotEmpty();
    assertThat(refused.stream().filter(row -> "unknown".equals(row.reason())).count())
        .as("once per address and reason within the hour")
        .isEqualTo(1);
    refused.forEach(
        row ->
            assertThat(String.valueOf(row.after()) + row.targetId())
                .doesNotContain("D".repeat(32))
                .doesNotContain(valid.substring(12)));
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SEC-147e the installation files: only /install/host.sh, /install/java.sh,"
          + " /downloads/argos-host-agent.tar.gz and pinned /downloads/host-agent/<file> with its"
          + " pinned SHA-256; traversal, unknown names, files in the directory that are not pinned"
          + " or differ, other methods: 404, 405 or 400, never another file or the UI page")
  void filesOnly() throws Exception {
    Files.writeString(downloads.resolve("evil.sh"), "#!/bin/sh\nid\n");
    Files.writeString(downloads.resolve("otelcol-contrib_0.0.1_linux_amd64.rpm"), "not a package");
    ApiTestClient anonymous = SecuritySuiteAccess.client(server, null);
    ApiTestClient.BinaryResponse ok = anonymous.getBinary("/install/host.sh");
    assertThat(ok.status()).isEqualTo(200);
    assertThat(ok.header("X-Content-Type-Options")).contains("nosniff");
    assertThat(ok.header("Content-Type"))
        .hasValueSatisfying(v -> assertThat(v).startsWith("text/plain"));
    for (String path :
        List.of(
            "/install/host.sh/",
            "/install/host.sh.bak",
            "/install/%2e%2e%2fhost.sh",
            "/install/HOST.SH",
            "/downloads/host-agent/evil.sh",
            "/downloads/host-agent/..%2Fevil.sh",
            "/downloads/host-agent/%2e%2e%2f%2e%2e%2fetc%2fpasswd",
            "/downloads/host-agent/otelcol-contrib_0.0.1_linux_amd64.rpm",
            "/downloads/host-agent/",
            "/downloads/argos-host-agent.tar.gz.sha256",
            "/downloads/")) {
      ApiTestClient.BinaryResponse r = anonymous.getBinary(path);
      String text = new String(r.body(), StandardCharsets.UTF_8);
      assertThat(r.status()).as(path).isIn(400, 404);
      assertThat(text)
          .as(path + ": no other file, never the UI page")
          .doesNotContain("id\n")
          .doesNotContain("#!")
          .doesNotContain("id=\"root\"");
      if (r.status() == 404) {
        // 400 is Tomcat's own refusal of an encoded slash before any servlet (its plain error
        // page); every 404 is ours and carries no HTML at all.
        assertThat(text).as(path).doesNotContain("<html");
      }
    }
    ApiTestClient write = SecuritySuiteAccess.client(server, null);
    assertThat(write.post("/install/host.sh", Map.of()).status()).isIn(403, 405);
    assertThat(write.put("/downloads/argos-host-agent.tar.gz", Map.of()).status()).isIn(403, 405);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-147f a java code's agent token envelope is bound to its code: copied onto another"
          + " java code's row it does not open, that exchange is 409 secret_unavailable, hands out"
          + " no token and uses nothing, while the owner code still works; host codes keep no"
          + " secret (a server without a master key does not start, T-SEC-52)")
  void envelopeBoundToCode() throws Exception {
    ApiResponse a = admin().post(CODES, body("java"));
    assertThat(a.status()).as(a.toString()).isEqualTo(201);
    String owner = a.json().path("data").path("code").asString();
    String ownerId = a.json().path("data").path("enrollment").path("id").asString();
    SECRETS.add(owner);
    ApiResponse b = admin().post(CODES, body("java"));
    assertThat(b.status()).as(b.toString()).isEqualTo(201);
    String other = b.json().path("data").path("code").asString();
    String otherId = b.json().path("data").path("enrollment").path("id").asString();
    SECRETS.add(other);
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "UPDATE argos.enrollment_codes SET app_token_enc = (SELECT app_token_enc FROM"
                    + " argos.enrollment_codes WHERE id = ?::uuid) WHERE id = ?::uuid")) {
      ps.setString(1, ownerId);
      ps.setString(2, otherId);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    // before T-SEC-147d, which blocks this address
    ApiTestClient anonymous = SecuritySuiteAccess.client(server, null);
    ApiResponse copied = enroll(anonymous, other, "java", "sec147-f.example.test");
    assertThat(copied.status()).as(copied.toString()).isEqualTo(409);
    assertThat(copied.errorCode()).contains("secret_unavailable");
    assertThat(copied.body()).doesNotContain("\"token\"");
    assertThat(uses(otherId)).as("a refused exchange uses nothing").isZero();

    ApiResponse own = enroll(anonymous, owner, "java", "sec147-f.example.test");
    assertThat(own.status()).as(own.toString()).isEqualTo(200);
    SECRETS.add(own.json().path("data").path("token").asString());
    assertThat(uses(ownerId)).isEqualTo(1);

    ApiResponse host = admin().post(CODES, body("host"));
    assertThat(host.status()).as(host.toString()).isEqualTo(201);
    SECRETS.add(host.json().path("data").path("code").asString());
    String hostId = host.json().path("data").path("enrollment").path("id").asString();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT app_token_enc IS NULL AND app_token_id IS NULL FROM argos.enrollment_codes"
                    + " WHERE id = ?::uuid")) {
      ps.setString(1, hostId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getBoolean(1)).as("a host code keeps no secret").isTrue();
      }
    }
  }

  private static int uses(String codeId) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT uses FROM argos.enrollment_codes WHERE id = ?::uuid")) {
      ps.setString(1, codeId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        return rs.getInt(1);
      }
    }
  }

  private static String pgDump() throws Exception {
    var result =
        env.postgresContainer()
            .execInContainer(
                "pg_dump",
                "--data-only",
                "--encoding=UTF8",
                "-U",
                "postgres",
                "-d",
                ServerTestEnvironment.DATABASE);
    assertThat(result.getExitCode()).as("pg_dump exit code").isZero();
    assertThat(result.getStdout()).contains("COPY ");
    return result.getStdout();
  }
}
