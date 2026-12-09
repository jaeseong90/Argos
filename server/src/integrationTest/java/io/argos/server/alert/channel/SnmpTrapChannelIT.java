/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.ndm.snmp4j.notify.TrapSender;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.FakeTrapReceiver;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * T-SV-367 (12 §5.14.2, ADR-0011 C-317): the SNMP trap channel end to end on a real server and
 * PostgreSQL, through the SNMP4J adapter ({@link TrapSender}), to an in-process SNMP4J receiver on
 * 127.0.0.1 ({@link FakeTrapReceiver}). No packet leaves the machine; no EMS is called. T-SV-367f
 * (no {@code org.snmp4j} outside {@code io.argos.server.ndm.snmp4j}) is the ArchUnit rule {@code
 * NdmReadOnlyRulesTest.SNMP4J_ONLY_IN_ADAPTER}.
 */
@Tag("integration")
@Tag("req:C-317")
@Tag("req:F-S06")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SnmpTrapChannelIT {

  static final String COMMUNITY = "ems-community-SnmpTrapChannelIT";
  static final String AUTH = "auth-pass-SnmpTrapChannelIT";
  static final String PRIV = "priv-pass-SnmpTrapChannelIT";
  static final String BASE = SnmpTrapOids.DEFAULT_BASE_OID;
  static final String PUBLIC_URL = "https://argos.example.test";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static Map<String, Object> props;
  private static FakeTrapReceiver ems;
  private static ApiTestClient admin;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-snmp-trap-it");
    TestMasterKey key = TestMasterKey.create(dir);
    props = new LinkedHashMap<>();
    props.put(key.property(), key.file().toString());
    props.put("argos.alert.allow-cidrs[0]", "127.0.0.1/32");
    props.put("argos.alert.snmp.bind-address", "127.0.0.1");
    props.put("argos.web.public-url", PUBLIC_URL);
    server = ArgosTestServer.start(env, props);
    admin = login();
    ems =
        FakeTrapReceiver.start()
            .community(COMMUNITY)
            .v3User("argos", "sha256", AUTH, "aes128", PRIV);
  }

  @AfterAll
  static void stop() {
    for (AutoCloseable c : new AutoCloseable[] {server, ems, env}) {
      try {
        if (c != null) {
          c.close();
        }
      } catch (Exception e) {
        // closing
      }
    }
  }

  private static ApiTestClient login() {
    TestUsers.TestUser user = new TestUsers(env).create(Role.ADMIN);
    // The CSRF filter accepts only argos.web.public-url's origin (16 §7.6); this server's public
    // URL is not its listen address, so the client sends that origin.
    ApiTestClient client = server.client().origin(PUBLIC_URL);
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static Map<String, Object> channel(String version, String pdu) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "snmp_trap");
    b.put("name", "ems-" + version + "-" + pdu + "-" + System.nanoTime());
    b.put("host", "127.0.0.1");
    b.put("port", ems.port());
    b.put("version", version);
    b.put("pdu", pdu);
    if (version.equals("v2c")) {
      b.put("community", COMMUNITY);
    } else {
      b.put("user", "argos");
      b.put("auth_passphrase", AUTH);
      b.put("priv_passphrase", PRIV);
    }
    return b;
  }

  private static JsonNode createAndTest(Map<String, Object> body) {
    ApiResponse created = admin.post("/api/v1/alerts/channels", body);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("channel").path("channel_id").asString();
    ApiResponse sent = admin.post("/api/v1/alerts/channels/" + id + "/test", null);
    assertThat(sent.status()).as(sent.toString()).isEqualTo(200);
    return sent.json().path("data");
  }

  private static long settingNumber(String key) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement s =
            c.prepareStatement("SELECT value #>> '{}' FROM argos.settings WHERE key = ?")) {
      s.setString(1, key);
      try (ResultSet r = s.executeQuery()) {
        return r.next() ? Long.parseLong(r.getString(1)) : 0;
      }
    }
  }

  private static String settingText(String key) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement s =
            c.prepareStatement("SELECT value #>> '{}' FROM argos.settings WHERE key = ?")) {
      s.setString(1, key);
      try (ResultSet r = s.executeQuery()) {
        return r.next() ? r.getString(1) : null;
      }
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-367a,e a v2c test trap carries the varbind table; snmp.engine_boots is stored before"
          + " the first send")
  void v2cTrap() throws Exception {
    long before = settingNumber("snmp.engine_boots");
    ems.clear();
    JsonNode result = createAndTest(channel("v2c", "trap"));
    assertThat(result.path("delivered").asBoolean()).as(result.toString()).isTrue();
    assertThat(result.path("status_code").asInt()).isZero();
    FakeTrapReceiver.Received r = ems.await(1, Duration.ofSeconds(10)).get(0);
    assertThat(r.type()).isEqualTo("trap");
    assertThat(r.securityName()).isEqualTo(COMMUNITY);
    assertThat(r.get(SnmpTrapOids.SNMP_TRAP_OID)).isEqualTo(BASE + ".0.3");
    assertThat(r.get(BASE + ".1.2")).isEqualTo("1");
    assertThat(r.get(BASE + ".1.3")).isEqualTo("1");
    assertThat(r.get(BASE + ".1.4")).isEqualTo("sample-app");
    assertThat(r.get(BASE + ".1.5")).isEqualTo("prod");
    assertThat(r.get(BASE + ".1.6")).isEqualTo("sample-app-1");
    assertThat(r.get(BASE + ".1.7")).isEqualTo("Sample alert rule");
    assertThat(r.get(BASE + ".1.11")).isEqualTo("2026-01-01T00:00:00Z");
    assertThat(r.get(BASE + ".1.12")).isEqualTo("Argos test notification");
    assertThat(r.get(BASE + ".1.13")).isEqualTo("https://argos.example.test/alerts");
    assertThat(r.get(BASE + ".1.14")).isEqualTo("team=sample");
    assertThat(r.get(BASE + ".1.15")).isEqualTo("1");
    assertThat(r.get(BASE + ".1.16")).isEqualTo("0");
    assertThat(r.variables()).containsKey(SnmpTrapOids.SYS_UP_TIME);
    assertThat(settingNumber("snmp.engine_boots")).isEqualTo(before + 1);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-367b,d a v3 authPriv trap (sha256, aes128) from this server's engine:"
          + " ndm.engine_id, shown as local_engine_id")
  void v3Trap() throws Exception {
    ems.clear();
    String engine = settingText("ndm.engine_id");
    if (engine != null) {
      ems.v3UserFor(engine, "argos", "sha256", AUTH, "aes128", PRIV);
    }
    JsonNode result = createAndTest(channel("v3", "trap"));
    assertThat(result.path("delivered").asBoolean()).as(result.toString()).isTrue();
    FakeTrapReceiver.Received r = ems.await(1, Duration.ofSeconds(10)).get(0);
    assertThat(r.version()).isEqualTo(3);
    assertThat(r.securityName()).isEqualTo("argos");
    assertThat(r.securityLevel()).isEqualTo(3);
    assertThat(r.get(BASE + ".1.4")).isEqualTo("sample-app");
    String engineId = settingText("ndm.engine_id");
    assertThat(engineId).matches("[0-9a-f]{10,64}");
    ApiResponse list = admin.get("/api/v1/alerts/channels");
    boolean shown = false;
    for (JsonNode c : list.json().path("data")) {
      if ("snmp_trap".equals(c.path("type").asString())) {
        assertThat(c.path("settings").path("local_engine_id").asString()).isEqualTo(engineId);
        shown = true;
      }
    }
    assertThat(shown).isTrue();
    assertThat(list.body()).doesNotContain(AUTH).doesNotContain(PRIV).doesNotContain(COMMUNITY);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-367c an inform needs the receiver's answer: error-status 0 is delivered, another"
          + " error-status is recorded, no answer is a time-out")
  void inform() {
    ems.clear();
    ems.informErrorStatus(0);
    JsonNode ok = createAndTest(channel("v3", "inform"));
    assertThat(ok.path("delivered").asBoolean()).as(ok.toString()).isTrue();
    assertThat(ems.received().get(0).type()).isEqualTo("inform");
    ems.informErrorStatus(5);
    JsonNode refused = createAndTest(channel("v2c", "inform"));
    assertThat(refused.path("delivered").asBoolean()).isFalse();
    assertThat(refused.path("error").asString()).isEqualTo("inform_error");
    assertThat(refused.path("status_code").asInt()).isEqualTo(5);
    ems.informErrorStatus(0).answerInforms(false);
    JsonNode silent = createAndTest(channel("v2c", "inform"));
    assertThat(silent.path("delivered").asBoolean()).isFalse();
    assertThat(silent.path("error").asString()).isEqualTo("inform_timeout");
    ems.answerInforms(true);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-367g the channel opens no listening port: the sending socket is ephemeral on the bind"
          + " address, and 162 stays free")
  void noListeningPort() throws Exception {
    int port = server.bean(TrapSender.class).localPort();
    assertThat(port).as("an ephemeral port").isGreaterThan(1024).isNotEqualTo(ems.port());
    assertThat(port).isNotIn(161, 162, 10161, 10162);
  }

  @Test
  @Order(5)
  @DisplayName("T-SV-367e every start increases snmp.engine_boots once, before its first send")
  void bootsPerStart() throws Exception {
    long before = settingNumber("snmp.engine_boots");
    server.close();
    server = ArgosTestServer.start(env, props);
    admin = login();
    ems.clear();
    JsonNode result = createAndTest(channel("v3", "trap"));
    assertThat(result.path("delivered").asBoolean()).as(result.toString()).isTrue();
    assertThat(settingNumber("snmp.engine_boots")).isEqualTo(before + 1);
    createAndTest(channel("v2c", "trap"));
    assertThat(settingNumber("snmp.engine_boots")).as("once per start").isEqualTo(before + 1);
  }
}
