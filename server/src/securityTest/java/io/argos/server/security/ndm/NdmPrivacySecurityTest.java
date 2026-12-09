/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.ndm;

import static io.argos.server.security.ndm.NdmSecuritySupport.ADMIN;
import static io.argos.server.security.ndm.NdmSecuritySupport.NETWORK;
import static io.argos.server.security.ndm.NdmSecuritySupport.credential;
import static io.argos.server.security.ndm.NdmSecuritySupport.device;
import static io.argos.server.security.ndm.NdmSecuritySupport.login;
import static io.argos.server.security.ndm.NdmSecuritySupport.secret;
import static io.argos.server.security.ndm.NdmSecuritySupport.serverProperties;
import static io.argos.server.security.ndm.NdmSecuritySupport.v2c;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.server.testing.snmp.FakeTrapSender;
import java.net.InetAddress;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * T-SEC-118a~c: personal data in NDM values (SEC-124 (1), docs/24 section 14, ADR-0011 C-307) with
 * the default privacy modes on a real server: a loopback switch answers with seeded sentinels in
 * sysContact, sysLocation, ifAlias and its LLDP remote port description; sysContact is stored
 * nowhere (mode off), the others only masked ({@code <email>}, {@code <phone>}) in PostgreSQL, the
 * API, ClickHouse and the server log; a trap whose varbinds carry sentinels is stored and shown
 * masked, the {@code sensitive} ifAlias varbind of linkDown as {@code ****}. Sentinels are random
 * per run; nothing leaves 127.0.0.1.
 */
@Tag("req:SEC-124")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NdmPrivacySecurityTest {

  private static final String LINK_DOWN = "1.3.6.1.6.3.1.1.5.3";

  private static final String CONTACT = secret("argosseed") + "@example.com";
  private static final String LOCATION_MAIL = secret("loc") + "@example.com";
  private static final String LOCATION_PHONE = phone();
  private static final String ALIAS_MAIL = secret("alias") + "@example.com";
  private static final String ALIAS_PHONE = phone();
  private static final String LLDP_MAIL = secret("lldp") + "@example.com";
  private static final String LLDP_PHONE = phone();
  private static final String VARBIND_MAIL = secret("vb") + "@example.com";
  private static final String VARBIND_PHONE = phone();
  private static final String VARBIND_ALIAS = secret("vbalias");

  /** Every value that must not be stored, shown or logged. */
  private static final List<String> SENTINELS =
      List.of(
          CONTACT,
          LOCATION_MAIL,
          LOCATION_PHONE,
          ALIAS_MAIL,
          ALIAS_PHONE,
          LLDP_MAIL,
          LLDP_PHONE,
          VARBIND_MAIL,
          VARBIND_PHONE,
          VARBIND_ALIAS);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static FakeSnmpAgent agent;
  private static String community;
  private static String pollCredential;
  private static String trapCredential;
  private static String deviceId;
  private static String entity;
  private static boolean trapsOn;

  /** A Korean mobile number, random per run. */
  private static String phone() {
    return String.format(
        "010-%04d-%04d",
        NdmSecuritySupport.RANDOM.nextInt(10_000), NdmSecuritySupport.RANDOM.nextInt(10_000));
  }

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Map<String, Object> p = serverProperties(true);
    p.put("argos.ndm.trap-bind", "127.0.0.1");
    p.put("argos.ndm.trap-port", "0");
    p.put("argos.ndm.trap-dir", Files.createTempDirectory("argos-ndm-sec-traps").toString());
    server = ArgosTestServer.start(env, p);
    admin = login(env, server, Role.ADMIN);

    JsonNode privacy = admin.get(ADMIN + "/traps/settings").json().path("data").path("privacy");
    assertThat(privacy.path("sys_contact").asString()).as("default").isEqualTo("off");
    assertThat(privacy.path("sys_location").asString()).as("default").isEqualTo("masked");
    assertThat(privacy.path("if_alias").asString()).as("default").isEqualTo("masked");
    assertThat(privacy.path("trap_varbinds").asString()).as("default").isEqualTo("masked");

    community = secret("comm-118-");
    agent =
        FakeSnmpAgent.builder()
            .community(community)
            .records(
                NdmSecuritySupport.switchRecords(
                    "sw-sec-118",
                    "NOC on call " + CONTACT,
                    "Rack 9, call " + LOCATION_PHONE + ", mail " + LOCATION_MAIL,
                    "cust " + ALIAS_MAIL,
                    "line " + ALIAS_PHONE,
                    "to " + LLDP_MAIL + " " + LLDP_PHONE))
            .liveSysUpTime()
            .start();
    pollCredential = credential(admin, v2c("sec-118-poll", community, List.of("127.0.0.1/32")));
    Map<String, Object> trap = v2c("sec-118-trap", community, List.of("127.0.0.1/32"));
    trap.put("usage", List.of("trap"));
    trapCredential = credential(admin, trap);
    ApiResponse created =
        admin.post(
            ADMIN + "/devices",
            device(agent.address().getHostAddress(), agent.port(), "sw-sec-118", pollCredential));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    deviceId = created.json().path("data").path("device_id").asString();
    entity = created.json().path("data").path("entity_id").asString();
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode d = admin.get(NETWORK + "/devices/" + entity).json().path("data");
              return "up".equals(d.path("device").path("state").asString())
                  && d.path("device").path("interfaces_total").asInt() == 2
                  && !d.path("sys_location").isNull()
                  && admin
                          .get(NETWORK + "/devices/" + entity + "/neighbors")
                          .json()
                          .path("data")
                          .size()
                      == 1;
            });
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (admin != null) {
        if (trapsOn) {
          admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
        }
        if (deviceId != null) {
          admin.delete(ADMIN + "/devices/" + deviceId);
        }
        for (String id : new String[] {pollCredential, trapCredential}) {
          if (id != null) {
            admin.delete(ADMIN + "/credentials/" + id);
          }
        }
      }
      if (agent != null) {
        agent.close();
      }
    } finally {
      if (server != null) {
        server.close();
      }
    }
    String log = NdmSecuritySupport.serverLog();
    for (String s : SENTINELS) {
      assertThat(log).as("server log").doesNotContain(s);
    }
    assertThat(log).as("server log").doesNotContain(community);
  }

  private static List<String> apiBodies() {
    List<String> bodies = new ArrayList<>();
    bodies.add(admin.get(NETWORK + "/devices").body());
    bodies.add(admin.get(NETWORK + "/devices/" + entity).body());
    bodies.add(admin.get(NETWORK + "/devices/" + entity + "/interfaces").body());
    bodies.add(admin.get(NETWORK + "/devices/" + entity + "/neighbors").body());
    bodies.add(admin.get(NETWORK + "/devices/" + entity + "/hardware").body());
    bodies.add(admin.get(ADMIN + "/devices").body());
    bodies.add(admin.get(ADMIN + "/devices/" + deviceId).body());
    return bodies;
  }

  private static void nowhere(List<String> sentinels) throws Exception {
    for (String body : apiBodies()) {
      for (String s : sentinels) {
        assertThat(body).as("API").doesNotContain(s);
      }
    }
    String dump = NdmSecuritySupport.pgDump(env);
    for (String s : sentinels) {
      assertThat(dump).as("PostgreSQL dump").doesNotContain(s);
    }
    assertThat(NdmSecuritySupport.clickHouseHits(env, sentinels)).as("ClickHouse").isEmpty();
    String log = NdmSecuritySupport.serverLog();
    for (String s : sentinels) {
      assertThat(log).as("server log").doesNotContain(s);
    }
  }

  private static List<String> column(String sql) throws Exception {
    List<String> out = new ArrayList<>();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setString(1, deviceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-118a sysContact (default off) is not stored, shown or logged: the column is empty and"
          + " the sentinel is in no API response, PostgreSQL or ClickHouse value or log line")
  void sysContactOff() throws Exception {
    JsonNode d = admin.get(NETWORK + "/devices/" + entity).json().path("data");
    assertThat(d.path("sys_contact").isNull()).as(d.toString()).isTrue();
    assertThat(column("SELECT sys_contact FROM argos.ndm_devices WHERE id = ?::uuid"))
        .containsExactly((String) null);
    nowhere(List.of(CONTACT));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-118b sysLocation, ifAlias and the LLDP remote port description are stored and shown"
          + " masked (<email>, <phone>), the raw values nowhere")
  void masked() throws Exception {
    String location = "Rack 9, call <phone>, mail <email>";
    JsonNode d = admin.get(NETWORK + "/devices/" + entity).json().path("data");
    assertThat(d.path("sys_location").asString()).isEqualTo(location);
    assertThat(column("SELECT sys_location FROM argos.ndm_devices WHERE id = ?::uuid"))
        .containsExactly(location);

    List<String> aliases = new ArrayList<>();
    for (JsonNode i :
        admin.get(NETWORK + "/devices/" + entity + "/interfaces").json().path("data")) {
      aliases.add(i.path("if_alias").asString());
    }
    assertThat(aliases).containsExactlyInAnyOrder("cust <email>", "line <phone>");
    assertThat(
            column(
                "SELECT if_alias FROM argos.ndm_interfaces WHERE device_id = ?::uuid ORDER BY"
                    + " if_index"))
        .containsExactly("cust <email>", "line <phone>");

    JsonNode n =
        admin.get(NETWORK + "/devices/" + entity + "/neighbors").json().path("data").get(0);
    assertThat(n.path("remote_port_desc").asString()).isEqualTo("to <email> <phone>");
    assertThat(column("SELECT remote_port_desc FROM argos.ndm_neighbors WHERE device_id = ?::uuid"))
        .containsExactly("to <email> <phone>");

    nowhere(List.of(LOCATION_MAIL, LOCATION_PHONE, ALIAS_MAIL, ALIAS_PHONE, LLDP_MAIL, LLDP_PHONE));
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-118c trap varbinds are stored and shown masked, the sensitive ifAlias varbind as"
          + " '****'; the raw values are in no API response, ClickHouse value or log line")
  void trapVarbinds() throws Exception {
    ApiResponse on = admin.put(ADMIN + "/traps/settings", Map.of("enabled", true));
    assertThat(on.status()).as(on.toString()).isEqualTo(200);
    trapsOn = true;
    try {
      Awaitility.await()
          .atMost(Duration.ofSeconds(15))
          .until(
              () ->
                  admin
                      .get(ADMIN + "/traps/settings")
                      .json()
                      .path("data")
                      .path("listening")
                      .asBoolean());
      int port =
          admin.get(ADMIN + "/traps/settings").json().path("data").path("bound_port").asInt();
      InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
      try (FakeTrapSender sender = new FakeTrapSender(loopback, loopback, port)) {
        List<VarBind> vbs = new ArrayList<>();
        vbs.add(FakeTrapSender.integer("1.3.6.1.2.1.2.2.1.1.1", 1));
        vbs.add(FakeTrapSender.text("1.3.6.1.2.1.31.1.1.1.18.1", "core " + VARBIND_ALIAS));
        vbs.add(
            FakeTrapSender.text(
                "1.3.6.1.4.1.99999.9.1.0", "user " + VARBIND_MAIL + " tel " + VARBIND_PHONE));
        sender.v2cTrap(community, Oid.parse(LINK_DOWN), vbs);
      }
      JsonNode[] found = new JsonNode[1];
      Awaitility.await()
          .atMost(Duration.ofSeconds(30))
          .pollInterval(Duration.ofMillis(500))
          .until(
              () -> {
                for (JsonNode t : admin.get(NETWORK + "/traps?limit=500").json().path("data")) {
                  if (LINK_DOWN.equals(t.path("trap_oid").asString())
                      && "127.0.0.1".equals(t.path("source").asString())) {
                    found[0] = t;
                    return true;
                  }
                }
                return false;
              });
      ApiResponse detail = admin.get(NETWORK + "/traps/" + found[0].path("id").asString());
      assertThat(detail.status()).as(detail.toString()).isEqualTo(200);
      JsonNode vbs = detail.json().path("data").path("varbinds");
      assertThat(vbs.size()).isEqualTo(3);
      assertThat(vbs.get(1).path("value").asString()).as("ifAlias is sensitive").isEqualTo("****");
      assertThat(vbs.get(2).path("value").asString()).isEqualTo("user <email> tel <phone>");
      // Masked before storage: the masked text is in ClickHouse, the raw values nowhere.
      assertThat(NdmSecuritySupport.clickHouseHits(env, List.of("user <email> tel <phone>")))
          .as("the masked varbind in ClickHouse")
          .anyMatch(h -> h.contains("ndm_trap"));
      List<String> raw = List.of(VARBIND_MAIL, VARBIND_PHONE, VARBIND_ALIAS);
      for (String s : raw) {
        assertThat(detail.body()).doesNotContain(s);
        assertThat(admin.get(NETWORK + "/traps?limit=500").body()).doesNotContain(s);
      }
      nowhere(raw);
    } finally {
      ApiResponse off = admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
      assertThat(off.status()).as(off.toString()).isEqualTo(200);
      trapsOn = false;
    }
  }
}
