/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.ndm;

import static io.argos.server.security.ndm.NdmSecuritySupport.ADMIN;
import static io.argos.server.security.ndm.NdmSecuritySupport.NETWORK;
import static io.argos.server.security.ndm.NdmSecuritySupport.credential;
import static io.argos.server.security.ndm.NdmSecuritySupport.detail;
import static io.argos.server.security.ndm.NdmSecuritySupport.device;
import static io.argos.server.security.ndm.NdmSecuritySupport.item;
import static io.argos.server.security.ndm.NdmSecuritySupport.login;
import static io.argos.server.security.ndm.NdmSecuritySupport.loopback;
import static io.argos.server.security.ndm.NdmSecuritySupport.secret;
import static io.argos.server.security.ndm.NdmSecuritySupport.serverProperties;
import static io.argos.server.security.ndm.NdmSecuritySupport.test;
import static io.argos.server.security.ndm.NdmSecuritySupport.v2c;
import static io.argos.server.security.ndm.NdmSecuritySupport.v3;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.MasterKey;
import io.argos.server.secrets.MasterKeyRing;
import io.argos.server.secrets.SecretField;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.security.ndm.NdmSecuritySupport.Cli;
import io.argos.server.security.ndm.NdmSecuritySupport.Interceptor;
import io.argos.server.storage.postgres.secrets.SecretsRekeyService;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.storage.clickhouse.MemoryBudget;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SEC-115a~e: SNMP credentials (SEC-120, docs/24 section 3.3, ADR-0011 C-307) on a real server
 * with real login sessions: only administrators reach the network administration API; a secret
 * whose envelope cannot be opened (key not loaded, envelope of another row) is 409 {@code
 * secret_unavailable} in the connection test and CRITICAL {@code secret_unavailable} in collection,
 * with nothing sent; communities and v3 passphrases are in no response, error body, audit row,
 * PostgreSQL or ClickHouse value, server log or diagnostic bundle, and the columns hold master key
 * envelopes; nothing is sent to an address outside a credential's scope (an intercepting UDP port
 * on 127.0.0.3 receives nothing, a narrowed scope stops the polls at once); after {@code secrets
 * rekey} the credentials still open and {@code secrets verify} lists the three NDM columns. Every
 * device is a loopback address ({@code argos.testing.ndm-allow-loopback=true}); secrets are random
 * per run and never printed.
 */
@Tag("req:SEC-120")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NdmCredentialSecurityTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** In every request body of the role matrix: must never reach a log. */
  private static final String SEED = secret("ARGOSSEEDndm");

  private static final List<String> SECRETS = new ArrayList<>(List.of(SEED));
  private static final List<String> DEVICES = new ArrayList<>();
  private static final List<String> CREDENTIALS = new ArrayList<>();
  private static final List<AutoCloseable> CLOSE = new ArrayList<>();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static Instant started;

  @BeforeAll
  static void start() {
    started = Instant.now().minusSeconds(1);
    env = SecuritySuiteAccess.environment();
    server = ArgosTestServer.start(env, serverProperties(true));
    admin = login(env, server, Role.ADMIN);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (admin != null) {
        for (String id : DEVICES) {
          admin.delete(ADMIN + "/devices/" + id);
        }
        for (String id : CREDENTIALS) {
          admin.delete(ADMIN + "/credentials/" + id);
        }
      }
      for (AutoCloseable c : CLOSE) {
        c.close();
      }
    } finally {
      if (server != null) {
        server.close();
      }
    }
    String log = NdmSecuritySupport.serverLog();
    for (String s : SECRETS) {
      assertThat(log).as("server log").doesNotContain(s);
    }
  }

  private static String keep(String credentialId) {
    CREDENTIALS.add(credentialId);
    return credentialId;
  }

  private static JsonNode keepDevice(ApiResponse created) {
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode d = created.json().path("data");
    DEVICES.add(0, d.path("device_id").asString());
    return d;
  }

  private static void deleteDevice(JsonNode d) {
    ApiResponse r = admin.delete(ADMIN + "/devices/" + d.path("device_id").asString());
    assertThat(r.status()).as(r.toString()).isEqualTo(204);
    DEVICES.remove(d.path("device_id").asString());
  }

  private static void deleteCredential(String id) {
    ApiResponse r = admin.delete(ADMIN + "/credentials/" + id);
    assertThat(r.status()).as(r.toString()).isEqualTo(204);
    CREDENTIALS.remove(id);
  }

  private static void noSecret(String where, String text) {
    for (String s : SECRETS) {
      assertThat(text).as(where).doesNotContain(s);
    }
  }

  private static String envelope(String credentialId, String column) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT encode("
                    + column
                    + ", 'escape') FROM argos.ndm_credentials WHERE id = ?::uuid")) {
      ps.setString(1, credentialId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        return rs.getString(1);
      }
    }
  }

  private static void setEnvelope(String credentialId, String column, String envelope)
      throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "UPDATE argos.ndm_credentials SET "
                    + column
                    + " = convert_to(?, 'UTF8') WHERE id = ?::uuid")) {
      ps.setString(1, envelope);
      ps.setString(2, credentialId);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-115a viewers and operators get 403 on every network administration endpoint, anonymous"
          + " requests 401; nothing changes")
  void roles() {
    String community = secret("comm-a-");
    SECRETS.add(community);
    String cred =
        keep(
            credential(
                admin, v2c("sec-a-" + UUID.randomUUID(), community, List.of("127.0.0.2/32"))));
    String id = UUID.randomUUID().toString();
    Map<String, Object> body = v2c("sec-a-body", SEED, List.of("127.0.0.0/8"));
    body.put("address", "127.0.0.2");
    body.put("csv", "address,port\n127.0.0.2,161");
    body.put("enabled", true);
    body.put("cidrs", List.of("127.0.0.0/24"));
    List<String[]> calls =
        List.of(
            new String[] {"GET", ADMIN + "/devices"},
            new String[] {"POST", ADMIN + "/devices"},
            new String[] {"GET", ADMIN + "/devices/" + id},
            new String[] {"PUT", ADMIN + "/devices/" + id},
            new String[] {"DELETE", ADMIN + "/devices/" + id},
            new String[] {"POST", ADMIN + "/devices/import"},
            new String[] {"POST", ADMIN + "/devices/test"},
            new String[] {"GET", ADMIN + "/devices/" + id + "/dependencies"},
            new String[] {"PUT", ADMIN + "/devices/" + id + "/dependencies"},
            new String[] {"PUT", ADMIN + "/interfaces/1"},
            new String[] {"POST", ADMIN + "/profiles/reload"},
            new String[] {"GET", ADMIN + "/credentials"},
            new String[] {"POST", ADMIN + "/credentials"},
            new String[] {"GET", ADMIN + "/credentials/" + cred},
            new String[] {"PUT", ADMIN + "/credentials/" + cred},
            new String[] {"DELETE", ADMIN + "/credentials/" + cred},
            new String[] {"GET", ADMIN + "/traps/settings"},
            new String[] {"PUT", ADMIN + "/traps/settings"},
            new String[] {"GET", ADMIN + "/traps/overrides"},
            new String[] {"PUT", ADMIN + "/traps/overrides"},
            new String[] {"GET", ADMIN + "/traps/unmatched-sources"},
            new String[] {"GET", ADMIN + "/discovery/ranges"},
            new String[] {"POST", ADMIN + "/discovery/ranges"},
            new String[] {"GET", ADMIN + "/discovery/ranges/" + id},
            new String[] {"PUT", ADMIN + "/discovery/ranges/" + id},
            new String[] {"DELETE", ADMIN + "/discovery/ranges/" + id},
            new String[] {"POST", ADMIN + "/discovery/ranges/" + id + "/run"},
            new String[] {"GET", ADMIN + "/discovery/ranges/" + id + "/runs"},
            new String[] {"GET", ADMIN + "/discovery/runs/" + id + "/results"},
            new String[] {"GET", ADMIN + "/recommended-rules"},
            new String[] {"POST", ADMIN + "/recommended-rules/apply"});
    int devicesBefore = admin.get(ADMIN + "/devices").json().path("data").size();
    String credentialBefore =
        admin.get(ADMIN + "/credentials/" + cred).json().path("data").toString();
    for (Role role : List.of(Role.VIEWER, Role.OPERATOR)) {
      ApiTestClient c = login(env, server, role);
      for (String[] call : calls) {
        ApiResponse r = c.send(call[0], call[1], "GET".equals(call[0]) ? null : body, Map.of());
        assertThat(r.status()).as(role + " " + call[0] + " " + call[1]).isEqualTo(403);
        noSecret("403 body", r.body());
      }
    }
    ApiTestClient anonymous = server.client().newBrowser();
    anonymous.fetchCsrf();
    for (String[] call : calls) {
      ApiResponse r =
          anonymous.send(call[0], call[1], "GET".equals(call[0]) ? null : body, Map.of());
      assertThat(r.status()).as("anonymous " + call[0] + " " + call[1]).isEqualTo(401);
    }
    assertThat(admin.get(ADMIN + "/devices").json().path("data").size()).isEqualTo(devicesBefore);
    assertThat(admin.get(ADMIN + "/credentials/" + cred).json().path("data").toString())
        .isEqualTo(credentialBefore);
    deleteCredential(cred);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-115b a secret whose master key is not loaded (or the envelope of another row) is 409"
          + " secret_unavailable in the connection test and CRITICAL secret_unavailable in"
          + " collection, audited, nothing sent")
  void secretUnavailable() throws Exception {
    String c1 = secret("comm-b1-");
    String c2 = secret("comm-b2-");
    SECRETS.add(c1);
    SECRETS.add(c2);
    List<String> scope = List.of("127.0.0.6/32");
    String missingKey = keep(credential(admin, v2c("sec-b-missing-key", c1, scope)));
    String otherRow = keep(credential(admin, v2c("sec-b-other-row", c2, scope)));
    // The envelope of another row: its AAD names that row (authentication fails).
    setEnvelope(otherRow, "community_enc", envelope(missingKey, "community_enc"));
    // An envelope with the right AAD under a key this server does not hold (a restored backup of
    // another installation, a removed previous key): the key id is unknown.
    TestMasterKey stranger =
        TestMasterKey.create(Files.createTempDirectory("argos-ndm-sec-stranger"));
    SECRETS.add(stranger.hex());
    MasterKeyRing ring = MasterKeyRing.of(MasterKey.parse(stranger.hex()), List.of());
    try {
      setEnvelope(
          missingKey,
          "community_enc",
          SecretField.NDM_COMMUNITY.encryptString(new EnvelopeCipher(ring), c1, missingKey));
    } finally {
      ring.destroy();
    }

    try (Interceptor target = new Interceptor(loopback(6))) {
      ApiTestClient tester = login(env, server, Role.ADMIN);
      ApiResponse unknownKey =
          tester.post(ADMIN + "/devices/test", test(target.address(), target.port(), missingKey));
      assertThat(unknownKey.status()).as(unknownKey.toString()).isEqualTo(409);
      assertThat(unknownKey.errorCode()).hasValue("secret_unavailable");
      assertThat(detail(unknownKey, "secret")).isEqualTo("unknown_key");
      noSecret("409 body", unknownKey.body());
      ApiResponse wrongRow =
          tester.post(ADMIN + "/devices/test", test(target.address(), target.port(), otherRow));
      assertThat(wrongRow.status()).as(wrongRow.toString()).isEqualTo(409);
      assertThat(wrongRow.errorCode()).hasValue("secret_unavailable");
      assertThat(detail(wrongRow, "secret")).isEqualTo("authentication_failed");
      noSecret("409 body", wrongRow.body());

      List<AuditLog.Row> tested =
          AuditLog.rows(env, "NDM_DEVICE_TESTED").stream()
              .filter(r -> r.ts().isAfter(started) && target.address().equals(r.targetName()))
              .toList();
      assertThat(tested).hasSize(2);
      assertThat(tested).extracting(AuditLog.Row::reason).containsOnly("secret_unavailable");
      assertThat(tested).extracting(AuditLog.Row::result).doesNotContain("success");

      // Collection: both devices CRITICAL secret_unavailable, nothing sent to either.
      JsonNode a =
          keepDevice(
              admin.post(
                  ADMIN + "/devices",
                  device(target.address(), target.port(), "sec-b-1", missingKey)));
      Map<String, Object> second = device(target.address(), target.port(), "sec-b-2", otherRow);
      second.put("namespace", "sec-b");
      JsonNode b = keepDevice(admin.post(ADMIN + "/devices", second));
      for (JsonNode d : List.of(a, b)) {
        String entity = d.path("entity_id").asString();
        Awaitility.await()
            .atMost(Duration.ofSeconds(40))
            .pollInterval(Duration.ofMillis(500))
            .until(
                () -> {
                  JsonNode i = item(admin, entity, "snmp_reachability");
                  return "critical".equals(i.path("status").asString())
                      && "secret_unavailable".equals(i.path("reason").asString());
                });
        noSecret("monitoring", admin.get(NETWORK + "/devices/" + entity + "/monitoring").body());
      }
      assertThat(target.received()).as("datagrams sent to the device").isZero();
      deleteDevice(a);
      deleteDevice(b);
    }
    deleteCredential(missingKey);
    deleteCredential(otherRow);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-115c communities and v3 passphrases are in no response, error body, audit row,"
          + " PostgreSQL dump, ClickHouse value, server log or diagnostic bundle; the columns hold"
          + " envelopes")
  void writeOnly() throws Exception {
    String community = secret("comm-c-");
    String user = "secops" + secret("").substring(0, 6);
    String auth = secret("auth-c-");
    String priv = secret("priv-c-");
    SECRETS.addAll(List.of(community, auth, priv));
    FakeSnmpAgent agent =
        FakeSnmpAgent.builder()
            .community(community)
            .v3User(user, AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv)
            .records(NdmSecuritySupport.plainSwitch("sw-sec-c"))
            .liveSysUpTime()
            .start();
    CLOSE.add(agent);
    List<String> scope = List.of("127.0.0.1/32");
    List<String> bodies = new ArrayList<>();

    ApiResponse created = admin.post(ADMIN + "/credentials", v2c("sec-c-v2c", community, scope));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    bodies.add(created.body());
    String v2cId = keep(created.json().path("data").path("id").asString());
    assertThat(created.json().path("data").path("community_set").asBoolean()).isTrue();
    ApiResponse createdV3 =
        admin.post(ADMIN + "/credentials", v3("sec-c-v3", user, auth, priv, scope));
    assertThat(createdV3.status()).as(createdV3.toString()).isEqualTo(201);
    bodies.add(createdV3.body());
    String v3Id = keep(createdV3.json().path("data").path("id").asString());
    assertThat(createdV3.json().path("data").path("auth_passphrase_set").asBoolean()).isTrue();
    assertThat(createdV3.json().path("data").path("priv_passphrase_set").asBoolean()).isTrue();

    // Responses: list, one, a change without the secret.
    bodies.add(admin.get(ADMIN + "/credentials").body());
    bodies.add(admin.get(ADMIN + "/credentials/" + v2cId).body());
    bodies.add(admin.get(ADMIN + "/credentials/" + v3Id).body());
    Map<String, Object> rename = new LinkedHashMap<>();
    rename.put("name", "sec-c-v2c-renamed");
    rename.put("version", "v2c");
    rename.put("scope", scope);
    ApiResponse renamed = admin.put(ADMIN + "/credentials/" + v2cId, rename);
    assertThat(renamed.status()).as(renamed.toString()).isEqualTo(200);
    bodies.add(renamed.body());

    // Error bodies never echo a secret.
    ApiResponse tooLong =
        admin.post(ADMIN + "/credentials", v2c("sec-c-long", community + "x".repeat(300), scope));
    assertThat(tooLong.status()).as(tooLong.toString()).isEqualTo(400);
    bodies.add(tooLong.body());
    ApiResponse duplicate = admin.post(ADMIN + "/credentials", v2c("sec-c-v3", community, scope));
    assertThat(duplicate.status()).as(duplicate.toString()).isEqualTo(409);
    bodies.add(duplicate.body());
    // aes256 without the key extension is refused (docs/24 section 3.2); DES is accepted (legacy).
    Map<String, Object> ambiguous = v3("sec-c-aes256", user, auth, priv, scope);
    ambiguous.put("priv_protocol", "aes256");
    ApiResponse refused = admin.post(ADMIN + "/credentials", ambiguous);
    assertThat(refused.status()).as(refused.toString()).isEqualTo(400);
    assertThat(detail(refused, "priv_protocol")).isEqualTo("unknown");
    bodies.add(refused.body());
    Map<String, Object> noAuth = v3("sec-c-noauth", user, auth, priv, scope);
    noAuth.remove("auth_protocol");
    noAuth.remove("auth_passphrase");
    ApiResponse noAuthPriv = admin.post(ADMIN + "/credentials", noAuth);
    assertThat(noAuthPriv.status()).as("noAuthNoPriv refused: " + noAuthPriv).isEqualTo(400);
    assertThat(detail(noAuthPriv, "auth_protocol")).isEqualTo("required");
    bodies.add(noAuthPriv.body());

    // Connection tests with both credentials (the secrets open and work), and a polled device.
    String address = agent.address().getHostAddress();
    ApiResponse t2 = admin.post(ADMIN + "/devices/test", test(address, agent.port(), v2cId));
    assertThat(t2.status()).as(t2.toString()).isEqualTo(200);
    assertThat(t2.json().path("data").path("ok").asBoolean()).as(t2.body()).isTrue();
    bodies.add(t2.body());
    ApiResponse t3 = admin.post(ADMIN + "/devices/test", test(address, agent.port(), v3Id));
    assertThat(t3.status()).as(t3.toString()).isEqualTo(200);
    assertThat(t3.json().path("data").path("ok").asBoolean()).as(t3.body()).isTrue();
    bodies.add(t3.body());
    JsonNode d =
        keepDevice(admin.post(ADMIN + "/devices", device(address, agent.port(), "sec-c", v3Id)));
    String entity = d.path("entity_id").asString();
    Awaitility.await()
        .atMost(Duration.ofSeconds(40))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> "ok".equals(item(admin, entity, "snmp_reachability").path("status").asString()));
    bodies.add(admin.get(NETWORK + "/devices/" + entity).body());
    bodies.add(admin.get(NETWORK + "/devices/" + entity + "/monitoring").body());
    bodies.add(admin.get(ADMIN + "/devices/" + d.path("device_id").asString()).body());
    for (String b : bodies) {
      noSecret("response", b);
    }

    // The columns hold envelopes of the server's key (AAD ndm_credentials:<column>:<id>).
    String kid = MasterKey.parse(env.masterKey().hex()).kid();
    assertThat(envelope(v2cId, "community_enc")).startsWith("v1:" + kid + ":");
    assertThat(envelope(v3Id, "auth_key_enc")).startsWith("v1:" + kid + ":");
    assertThat(envelope(v3Id, "priv_key_enc")).startsWith("v1:" + kid + ":");
    assertThat(envelope(v3Id, "community_enc")).isNull();

    // Audit rows of this class: created and updated rows exist, no secret anywhere in them.
    List<AuditLog.Row> rows =
        AuditLog.all(env).stream().filter(r -> r.ts().isAfter(started)).toList();
    assertThat(rows)
        .extracting(AuditLog.Row::action)
        .contains("NDM_CREDENTIAL_CREATED", "NDM_CREDENTIAL_UPDATED", "NDM_DEVICE_TESTED");
    for (AuditLog.Row r : rows) {
      noSecret("audit " + r.action(), r.toString());
    }

    // Storage and logs.
    noSecret("PostgreSQL dump", NdmSecuritySupport.pgDump(env));
    assertThat(NdmSecuritySupport.clickHouseHits(env, SECRETS)).as("ClickHouse").isEmpty();
    noSecret("server log", NdmSecuritySupport.serverLog());

    // The diagnostic bundle (with the server log of this JVM).
    Path out = Files.createTempDirectory("argos-ndm-sec-bundle");
    Cli bundle =
        NdmSecuritySupport.admin(
            env,
            "bundle",
            "--since",
            "24h",
            "--out",
            out.toString(),
            "--log-dir",
            SecuritySuiteAccess.logFile().getParent().toString(),
            "--json");
    assertThat(bundle.code()).as(bundle.err()).isZero();
    noSecret("bundle command output", bundle.out() + bundle.err());
    Path archive = Path.of(JSON.readTree(bundle.out()).path("file").asString());
    Map<String, byte[]> entries = ustar(Files.readAllBytes(archive));
    assertThat(entries).isNotEmpty();
    for (Map.Entry<String, byte[]> e : entries.entrySet()) {
      noSecret("bundle " + e.getKey(), new String(e.getValue(), StandardCharsets.UTF_8));
    }

    deleteDevice(d);
    deleteCredential(v2cId);
    deleteCredential(v3Id);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-115d nothing is sent outside a credential's scope: device, CSV and connection test"
          + " refused or stopped, an intercepting UDP port receives 0 datagrams, a narrowed scope"
          + " stops the polls at once")
  void scope() throws Exception {
    InetAddress outside = loopback(3);
    // Only this class creates NDM credentials in the suite's database; none may cover .3.
    for (JsonNode c : admin.get(ADMIN + "/credentials").json().path("data")) {
      for (JsonNode cidr : c.path("scope")) {
        assertThat(AddressRange.parse(cidr.asString()).contains(outside))
            .as("an existing credential covers %s", outside)
            .isFalse();
      }
    }
    String cx = secret("comm-dx-");
    String cz = secret("comm-dz-");
    SECRETS.add(cx);
    SECRETS.add(cz);
    String pinned = keep(credential(admin, v2c("sec-d-x", cx, List.of("127.0.0.2/32"))));
    FakeSnmpAgent narrowed =
        FakeSnmpAgent.builder()
            .bind(loopback(4), 0)
            .community(cz)
            .records(NdmSecuritySupport.plainSwitch("sw-sec-d"))
            .liveSysUpTime()
            .start();
    CLOSE.add(narrowed);
    String wide =
        keep(credential(admin, v2c("sec-d-z", cz, List.of("127.0.0.4/32", "127.0.0.5/32"))));

    try (Interceptor trap = new Interceptor(outside)) {
      String address = trap.address();
      ApiResponse outOfScope =
          admin.post(ADMIN + "/devices", device(address, trap.port(), "sec-d-x", pinned));
      assertThat(outOfScope.status()).as(outOfScope.toString()).isEqualTo(400);
      assertThat(detail(outOfScope, "credential_id")).isEqualTo("credential_out_of_scope");

      ApiTestClient tester = login(env, server, Role.ADMIN);
      ApiResponse t = tester.post(ADMIN + "/devices/test", test(address, trap.port(), pinned));
      assertThat(t.status()).as(t.toString()).isEqualTo(200);
      JsonNode steps = t.json().path("data").path("steps");
      assertThat(t.json().path("data").path("ok").asBoolean()).isFalse();
      assertThat(steps.size()).as(t.body()).isEqualTo(2);
      assertThat(steps.get(1).path("step").asString()).isEqualTo("scope");
      assertThat(steps.get(1).path("reason").asString()).isEqualTo("credential_out_of_scope");
      ApiResponse auto = tester.post(ADMIN + "/devices/test", test(address, trap.port(), null));
      assertThat(auto.status()).as(auto.toString()).isEqualTo(200);
      assertThat(auto.json().path("data").path("steps").get(1).path("reason").asString())
          .isEqualTo("no_credential");

      ApiResponse csv =
          admin.post(
              ADMIN + "/devices/import",
              Map.of(
                  "csv", "address,port,credential\n" + address + "," + trap.port() + ",sec-d-x"));
      assertThat(csv.status()).as(csv.toString()).isEqualTo(200);
      assertThat(csv.json().path("data").path("created").asInt()).isZero();
      assertThat(csv.json().path("data").path("refused").path("1").asString())
          .isEqualTo("credential_out_of_scope");

      // Without a pinned credential the device is stored, but no credential is in scope.
      JsonNode unpinned =
          keepDevice(
              admin.post(ADMIN + "/devices", device(address, trap.port(), "sec-d-auto", null)));

      // A device polled with an in-scope credential whose scope is then narrowed past it.
      JsonNode polled =
          keepDevice(
              admin.post(
                  ADMIN + "/devices",
                  device(narrowed.address().getHostAddress(), narrowed.port(), "sec-d-z", wide)));
      Awaitility.await()
          .atMost(Duration.ofSeconds(40))
          .pollInterval(Duration.ofMillis(500))
          .until(
              () ->
                  narrowed.requests() > 0
                      && "ok"
                          .equals(
                              item(admin, polled.path("entity_id").asString(), "snmp_reachability")
                                  .path("status")
                                  .asString()));
      Map<String, Object> narrower = new LinkedHashMap<>();
      narrower.put("name", "sec-d-z");
      narrower.put("version", "v2c");
      narrower.put("scope", List.of("127.0.0.5/32"));
      ApiResponse changed = admin.put(ADMIN + "/credentials/" + wide, narrower);
      assertThat(changed.status())
          .as("a narrower scope needs no secret: " + changed)
          .isEqualTo(200);
      Thread.sleep(2_000); // a run that started before the change ends
      narrowed.resetCounters();

      // Two reachability intervals and more: nothing reaches either address.
      Thread.sleep(25_000);
      assertThat(trap.received()).as("datagrams to %s", address).isZero();
      assertThat(narrowed.requests() + narrowed.rejected())
          .as("requests after the scope was narrowed")
          .isZero();
      JsonNode autoItem = item(admin, unpinned.path("entity_id").asString(), "snmp_reachability");
      assertThat(autoItem.path("status").asString()).isEqualTo("critical");
      assertThat(autoItem.path("reason").asString()).isEqualTo("no_credential");
      JsonNode narrowedItem = item(admin, polled.path("entity_id").asString(), "snmp_reachability");
      assertThat(narrowedItem.path("reason").asString()).isEqualTo("credential_out_of_scope");
      deleteDevice(unpinned);
      deleteDevice(polled);
    }
    deleteCredential(pinned);
    deleteCredential(wide);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SEC-115e after secrets rekey every NDM envelope names the new key, secrets verify lists"
          + " the three NDM columns all decrypted, and a server with only the new key opens the"
          + " credentials")
  void rekey() throws Exception {
    // Its own databases: the rotation touches every secret column.
    try (ServerTestEnvironment own =
        ServerTestEnvironment.builder().clickHouseMemoryLimit(MemoryBudget.GIB).start()) {
      TestMasterKey oldKey = own.masterKey();
      String community = secret("comm-e-");
      String user = "rekey" + secret("").substring(0, 6);
      String auth = secret("auth-e-");
      String priv = secret("priv-e-");
      List<String> secrets = List.of(community, auth, priv, oldKey.hex());
      SECRETS.addAll(List.of(community, auth, priv));
      FakeSnmpAgent agent =
          FakeSnmpAgent.builder()
              .community(community)
              .v3User(user, AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv)
              .records(NdmSecuritySupport.plainSwitch("sw-sec-e"))
              .liveSysUpTime()
              .start();
      CLOSE.add(agent);
      List<String> scope = List.of("127.0.0.1/32");
      String v2cId;
      String v3Id;
      try (ArgosTestServer first = ArgosTestServer.start(own, serverProperties(true))) {
        ApiTestClient a = login(own, first, Role.ADMIN);
        v2cId = credential(a, v2c("sec-e-v2c", community, scope));
        v3Id = credential(a, v3("sec-e-v3", user, auth, priv, scope));
      }

      TestMasterKey newKey = TestMasterKey.create(Files.createTempDirectory("argos-ndm-sec-rekey"));
      SECRETS.add(newKey.hex());
      String newKid = MasterKey.parse(newKey.hex()).kid();
      MasterKeyRing ring =
          MasterKeyRing.of(MasterKey.parse(newKey.hex()), List.of(MasterKey.parse(oldKey.hex())));
      try (Connection c = own.connect(PgAccount.APP)) {
        SecretsRekeyService service = SecretsRekeyService.over(c, ring);
        SecretsRekeyService.Result result = service.rekey(2, SecretsRekeyService.Progress.NONE);
        assertThat(result.failed()).isZero();
        assertThat(result.reencrypted()).isGreaterThanOrEqualTo(3);
        Map<SecretField, Map<String, Long>> kids = service.kidsInUse();
        for (SecretField f :
            List.of(
                SecretField.NDM_COMMUNITY, SecretField.NDM_AUTH_KEY, SecretField.NDM_PRIV_KEY)) {
          assertThat(kids.get(f)).as(f.name()).containsOnlyKeys(newKid);
        }
      } finally {
        ring.destroy();
      }
      String dump = NdmSecuritySupport.pgDump(own);
      for (String s : secrets) {
        assertThat(dump).as("PostgreSQL dump after rekey").doesNotContain(s);
      }

      Cli verify =
          NdmSecuritySupport.admin(
              own, "secrets", "verify", "--json", "--argos.master-key-file=" + newKey.file());
      noSecret("secrets verify output", verify.out() + verify.err());
      assertThat(verify.code()).as(verify.out() + verify.err()).isZero();
      JsonNode v = JSON.readTree(verify.out());
      assertThat(v.path("kid").asString()).isEqualTo(newKid);
      Map<String, Long> rows = new LinkedHashMap<>();
      for (JsonNode column : v.path("columns")) {
        if ("ndm_credentials".equals(column.path("table").asString())) {
          String name = column.path("column").asString();
          assertThat(column.path("present").asBoolean()).as(name).isTrue();
          assertThat(column.path("ok").asLong()).as(name).isEqualTo(column.path("rows").asLong());
          assertThat(column.path("kids")).extracting(JsonNode::asString).containsExactly(newKid);
          rows.put(name, column.path("rows").asLong());
        }
      }
      assertThat(rows).containsOnlyKeys("community_enc", "auth_key_enc", "priv_key_enc");
      assertThat(rows.values()).allMatch(n -> n >= 1);

      // The old key is gone: a server with the new key only opens both credentials.
      Files.delete(oldKey.file());
      Map<String, Object> p = serverProperties(true);
      p.put("argos.master-key-file", newKey.file().toString());
      try (ArgosTestServer second = ArgosTestServer.start(own, p)) {
        ApiTestClient a = login(own, second, Role.ADMIN);
        String address = agent.address().getHostAddress();
        for (String id : List.of(v2cId, v3Id)) {
          ApiResponse t = a.post(ADMIN + "/devices/test", test(address, agent.port(), id));
          assertThat(t.status()).as(t.toString()).isEqualTo(200);
          assertThat(t.json().path("data").path("ok").asBoolean()).as(t.body()).isTrue();
          noSecret("test after rekey", t.body());
        }
      }
    }
  }

  /** Reads a ustar.gz archive: name to content. */
  private static Map<String, byte[]> ustar(byte[] gz) throws IOException {
    Map<String, byte[]> out = new LinkedHashMap<>();
    byte[] all;
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
      all = in.readAllBytes();
    }
    int pos = 0;
    while (pos + 512 <= all.length) {
      byte[] h = Arrays.copyOfRange(all, pos, pos + 512);
      pos += 512;
      if (h[0] == 0) {
        continue;
      }
      String name = field(h, 0, 100);
      String prefix = field(h, 345, 155);
      long size = Long.parseLong(field(h, 124, 11), 8);
      out.put(
          prefix.isEmpty() ? name : prefix + "/" + name,
          Arrays.copyOfRange(all, pos, pos + (int) size));
      pos += (int) ((size + 511) / 512 * 512);
    }
    return out;
  }

  private static String field(byte[] h, int offset, int length) {
    int end = offset;
    while (end < offset + length && h[end] != 0) {
      end++;
    }
    return new String(h, offset, end - offset, StandardCharsets.US_ASCII).strip();
  }
}
