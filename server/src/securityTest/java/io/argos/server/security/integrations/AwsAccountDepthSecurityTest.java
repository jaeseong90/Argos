/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.integrations;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.aws.FakeAwsServer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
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
 * SEC-141 for the CloudWatch depth of AWS account connections (ADR-0011 C-347, docs/27 section 3.1
 * item 8): endpoint overrides only to the service's own AWS endpoint names, the secret key
 * write-only next to the new settings and the external id kept out of audit rows, and the {@code
 * aws_resource} entities of extra metrics seen only through the connection's teams. The AWS
 * endpoints are the in-process fake ({@code argos.testing.aws-endpoint}); real login sessions on
 * the real server.
 */
@Tag("req:SEC-141")
@Tag("req:C-347")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AwsAccountDepthSecurityTest {

  private static final String BASE = "/api/v1/admin/aws-accounts";
  private static final String RESOURCES = "/api/v1/aws/resources";
  private static final String KEY_ID = "AKIA0FAKEARGOSSEC141";
  private static final String ALPHANUMERIC =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
  private static final String QUEUE = "orders-dlq";
  private static final String FUNCTION = "nightly-export";

  /** A valid secret access key (40 characters) that starts with the leak sentinel. */
  private static final String SENTINEL = secret("ARGOSSEEDaw");

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeAwsServer fake;
  private static ApiTestClient admin;
  private static ApiTestClient member;
  private static ApiTestClient outsider;
  private static UUID team;
  private static String accountId;
  private static String externalId;

  private static String secret(String prefix) {
    SecureRandom r = new SecureRandom();
    StringBuilder b = new StringBuilder(prefix);
    while (b.length() < 40) {
      b.append(ALPHANUMERIC.charAt(r.nextInt(ALPHANUMERIC.length())));
    }
    return b.toString();
  }

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    fake = FakeAwsServer.start().user(KEY_ID, SENTINEL);
    fake.ec2(FakeAwsServer.Ec2Instance.running("i-0dd00000000000001", "m6i.large", Map.of()));
    fake.listed("AWS/SQS", "ApproximateAgeOfOldestMessage", Map.of("QueueName", QUEUE));
    fake.listed("AWS/Lambda", "Errors", Map.of("FunctionName", FUNCTION));
    fake.metric("ApproximateAgeOfOldestMessage", 120.0).metric("Errors", 2.0);
    Path dir = Files.createTempDirectory("argos-aws-depth-security");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.testing.aws-endpoint", fake.endpoint().toString());
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = SecuritySuiteAccess.start(p);
    admin = SecuritySuiteAccess.client(server, "admin");
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser m = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", m.id());
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", o.id());
    team = UUID.randomUUID();
    sql(
        "INSERT INTO argos.teams (id, name) VALUES (?, ?)",
        team,
        "aws-sec-" + team.toString().substring(0, 8));
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, m.id());
    member = login(m);
    outsider = login(o);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (server != null) {
        server.close();
      }
      String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
      assertThat(log).as("server log").doesNotContain(SENTINEL).doesNotContain(KEY_ID);
      if (fake != null) {
        assertThat(fake.requests()).allSatisfy(r -> assertThat(r.raw()).doesNotContain(SENTINEL));
      }
    } finally {
      if (fake != null) {
        fake.close();
      }
    }
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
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

  private static void clean(ApiResponse r) {
    assertThat(r.body()).as(r.path()).doesNotContain(SENTINEL).doesNotContain(KEY_ID);
  }

  private static Map<String, Object> extra(String ns, String metric, String stat, String dim) {
    Map<String, Object> e = new LinkedHashMap<>();
    e.put("namespace", ns);
    e.put("metric", metric);
    e.put("stat", stat);
    e.put("dimensions", Map.of(dim, "*"));
    e.put("resource_dimension", dim);
    return e;
  }

  private static Map<String, Object> body(
      String name, String key, Map<String, Object> extraMetric, List<String> teams) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("auth", "access_key");
    b.put("access_key_id", KEY_ID);
    if (key != null) {
      b.put("secret_access_key", key);
    }
    b.put("regions", List.of(FakeAwsServer.REGION));
    b.put("services", List.of("ec2"));
    b.put("monthly_cost_limit_usd", 200.0);
    b.put("extra_metrics", List.of(extraMetric));
    b.put("teams", teams);
    return b;
  }

  private static Map<String, Object> sqs(String name, String key) {
    return body(
        name,
        key,
        extra("AWS/SQS", "ApproximateAgeOfOldestMessage", "Maximum", "QueueName"),
        List.of(team.toString()));
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-141a endpoint overrides go only to the service's own AWS endpoint names: loopback,"
          + " link-local, IP literals, other domains, look-alike suffixes, user info, other AWS"
          + " hosts anyone can create (API Gateway, load balancers), another service's name,"
          + " http, other ports and paths are 400 on save and on the connection test; nothing is"
          + " stored and no AWS request is made")
  void endpointOverrides() throws Exception {
    String region = FakeAwsServer.REGION;
    int port = fake.endpoint().getPort();
    List<String[]> variants =
        List.of(
            new String[] {"https://127.0.0.1:" + port, "host_not_allowed"},
            new String[] {"https://localhost", "host_not_allowed"},
            new String[] {"https://169.254.169.254", "host_not_allowed"},
            new String[] {"https://[::1]", "host_not_allowed"},
            new String[] {"https://2130706433", "host_not_allowed"},
            new String[] {"https://evil.example.com", "host_not_allowed"},
            new String[] {
              "https://monitoring." + region + ".amazonaws.com.evil.example", "host_not_allowed"
            },
            new String[] {
              "https://monitoring." + region + ".amazonaws.com@evil.example", "host_not_allowed"
            },
            new String[] {
              "https://abc123.execute-api." + region + ".amazonaws.com", "host_not_allowed"
            },
            new String[] {"https://my-alb-1." + region + ".elb.amazonaws.com", "host_not_allowed"},
            new String[] {"https://sts." + region + ".amazonaws.com", "host_not_allowed"},
            new String[] {"http://monitoring." + region + ".amazonaws.com", "https_required"},
            new String[] {"file:///etc/passwd", "https_required"},
            new String[] {
              "https://monitoring." + region + ".amazonaws.com:8443", "port_not_allowed"
            },
            new String[] {
              "https://monitoring." + region + ".amazonaws.com/redirect", "path_not_allowed"
            });
    int requests = fake.requests().size();
    int audits = AuditLog.all(env).size();
    for (String[] v : variants) {
      Map<String, Object> b = sqs("sec-endpoint", SENTINEL);
      b.put("endpoints", List.of(Map.of("service", "monitoring", "url", v[0])));
      ApiResponse created = admin.post(BASE, b);
      assertThat(created.status()).as(v[0] + " " + created).isEqualTo(400);
      assertThat(created.body()).as(v[0]).contains("endpoints[0].url").contains(v[1]);
      clean(created);
      // The connection test is a heavy endpoint (rate limited); every variant is asked fresh.
      SecuritySuiteAccess.resetLimits(server);
      ApiResponse tested = admin.post(BASE + "/test", b);
      assertThat(tested.status()).as(v[0] + " " + tested).isEqualTo(400);
      clean(tested);
    }
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT count(*) FROM argos.aws_accounts WHERE name = ?")) {
      ps.setString(1, "sec-endpoint");
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getLong(1)).isZero();
      }
    }
    assertThat(fake.requests()).as("no AWS request for a refused override").hasSize(requests);
    assertThat(AuditLog.all(env)).hasSize(audits);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-141b the secret key stays write-only next to the C-347 settings: no answer (create,"
          + " read, list, presets, test, regenerate) holds it or the full key id, no column holds"
          + " it in clear (the settings column neither), audit rows hold neither it nor the"
          + " external id")
  void writeOnly() throws Exception {
    ApiResponse created = admin.post(BASE, sqs("sec-depth", SENTINEL));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    accountId = created.json().path("data").path("id").asString();
    externalId = created.json().path("data").path("external_id").asString();
    assertThat(externalId).hasSize(36);
    Map<String, Object> regen = sqs("sec-depth", null);
    regen.put("regenerate_external_id", true);
    ApiResponse regenerated = admin.put(BASE + "/" + accountId, regen);
    assertThat(regenerated.status()).as(regenerated.toString()).isEqualTo(200);
    String second = regenerated.json().path("data").path("external_id").asString();
    for (ApiResponse r :
        List.of(
            created,
            regenerated,
            admin.get(BASE),
            admin.get(BASE + "/" + accountId),
            admin.get(BASE + "/presets"),
            admin.post(BASE + "/" + accountId + "/test", Map.of()))) {
      assertThat(r.status()).as(r.path()).isBetween(200, 201);
      clean(r);
    }
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement("SELECT * FROM argos.aws_accounts WHERE id = ?::uuid")) {
      ps.setString(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        ResultSetMetaData md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) {
          Object v = rs.getObject(i);
          String text =
              v instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(v);
          assertThat(text).as(md.getColumnName(i)).doesNotContain(SENTINEL);
        }
      }
    }
    for (AuditLog.Row row : AuditLog.all(env)) {
      if (row.action().startsWith("AWS_ACCOUNT_")) {
        assertThat(row.before() + row.after() + row.reason() + row.targetName())
            .doesNotContain(SENTINEL)
            .doesNotContain(KEY_ID)
            .doesNotContain(externalId)
            .doesNotContain(second);
      }
    }
  }

  private static List<String> listed(ApiTestClient client, String path) {
    List<String> out = new ArrayList<>();
    for (JsonNode r : client.get(path).json().path("data")) {
      out.add(r.path("entity_id").asString(r.path("id").asString()));
    }
    return out;
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-141c an aws_resource of extra metrics is seen through its connection's teams only: a"
          + " team member lists and opens it, a user of no team gets neither it in a list nor its"
          + " detail (404 like an unknown entity); a resource of a connection without teams is"
          + " seen by administrators only")
  void resourceVisibility() {
    long queue =
        EntityIds.of(
            EntityKind.AWS_RESOURCE,
            "aws:"
                + FakeAwsServer.ACCOUNT
                + ":"
                + FakeAwsServer.REGION
                + ":AWS/SQS:QueueName="
                + QUEUE);
    String q = EntityIds.format(queue);
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> listed(member, RESOURCES).contains(q));
    assertThat(member.get(RESOURCES + "/" + q).status()).isEqualTo(200);
    assertThat(member.get("/api/v1/entities/" + q).status()).isEqualTo(200);
    assertThat(listed(outsider, RESOURCES)).doesNotContain(q);
    assertThat(listed(outsider, "/api/v1/entities?kind=aws_resource")).doesNotContain(q);
    assertThat(outsider.get(RESOURCES + "/" + q).status()).isEqualTo(404);
    assertThat(outsider.get("/api/v1/entities/" + q).status()).isEqualTo(404);
    assertThat(outsider.get(RESOURCES + "/" + EntityIds.format(queue + 1)).status()).isEqualTo(404);

    ApiResponse noTeams =
        admin.post(
            BASE,
            body(
                "sec-depth-noteam",
                SENTINEL,
                extra("AWS/Lambda", "Errors", "Sum", "FunctionName"),
                List.of()));
    assertThat(noTeams.status()).as(noTeams.toString()).isEqualTo(201);
    long fn =
        EntityIds.of(
            EntityKind.AWS_RESOURCE,
            "aws:"
                + FakeAwsServer.ACCOUNT
                + ":"
                + FakeAwsServer.REGION
                + ":AWS/Lambda:FunctionName="
                + FUNCTION);
    String f = EntityIds.format(fn);
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> listed(admin, RESOURCES).contains(f));
    assertThat(admin.get(RESOURCES + "/" + f).status()).isEqualTo(200);
    assertThat(listed(member, RESOURCES)).doesNotContain(f);
    assertThat(member.get(RESOURCES + "/" + f).status()).isEqualTo(404);
    assertThat(outsider.get(RESOURCES + "/" + f).status()).isEqualTo(404);
  }
}
