/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.alert;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.channel.ChannelConfig;
import io.argos.server.cli.AdminCli;
import io.argos.server.ndm.snmp4j.notify.TrapSender;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.MasterKey;
import io.argos.server.secrets.MasterKeyRing;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.FakeTrapReceiver;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.alert.TestTls;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.fakeagent.TestCertificates;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLContext;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * T-SEC-121 to T-SEC-124 (SEC-125, SEC-126; 16 §8.6, §8.7; ADR-0011 C-315~C-317): the secrets and
 * destinations of the Teams, Telegram, SNMP trap and templated webhook channels on real servers.
 * Every destination is an in-process receiver on 127.0.0.1 (HTTPS with the test PKI, SNMP4J UDP);
 * no Teams, Telegram, EMS or relay is called. The planted secrets are random per run and checked in
 * PostgreSQL, the API answers, the server log, the delivery rows and the diagnostic bundle.
 */
@Tag("req:SEC-125")
@Tag("req:SEC-126")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NewChannelsSecurityTest {

  private static final SecureRandom RANDOM = new SecureRandom();

  private static Path dir;
  private static TestMasterKey masterKey;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver teams;
  private static FakeWebhookReceiver telegram;
  private static FakeWebhookReceiver relay;
  private static FakeWebhookReceiver stolen;
  private static FakeTrapReceiver ems;
  private static final List<String> SECRETS = new ArrayList<>();
  private static final Map<String, String> IDS = new LinkedHashMap<>();
  private static String botToken;
  private static String community;
  private static String authPass;
  private static String privPass;
  private static String headerSecret;

  @BeforeAll
  static void start() throws Exception {
    dir = Files.createTempDirectory("argos-new-channels-security");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    teams = FakeWebhookReceiver.https(tls).respond(202);
    telegram = FakeWebhookReceiver.https(tls).body("{\"ok\":true}");
    relay = FakeWebhookReceiver.https(tls);
    stolen = FakeWebhookReceiver.https(tls);
    botToken = "424242:" + token();
    community = "community-" + token();
    authPass = "auth-" + token();
    privPass = "priv-" + token();
    headerSecret = "relay-" + token();
    SECRETS.addAll(List.of(botToken, community, authPass, privPass, headerSecret));
    ems =
        FakeTrapReceiver.start()
            .community(community)
            .v3User("argos", "sha256", authPass, "aes128", privPass);
    masterKey = TestMasterKey.create(dir);
    SECRETS.add(masterKey.hex());
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(masterKey.property(), masterKey.file().toString());
    p.put("argos.alert.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    p.put("argos.testing.notify-retry-delays", "100ms,100ms,100ms");
    p.put("argos.alert.snmp.bind-address", "127.0.0.1");
    server = SecuritySuiteAccess.start(p);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (server != null) {
        server.close();
      }
      // T-SEC-122a: no secret of this class in any line of the server log
      String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
      for (String secret : SECRETS) {
        assertThat(log).as("server log").doesNotContain(secret);
      }
    } finally {
      for (AutoCloseable c : new AutoCloseable[] {teams, telegram, relay, stolen, ems}) {
        if (c != null) {
          c.close();
        }
      }
    }
  }

  private static String token() {
    byte[] b = new byte[24];
    RANDOM.nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b).replace('-', 'x');
  }

  private static ApiTestClient admin(ArgosTestServer on) {
    SecuritySuiteAccess.resetLimits(on);
    return SecuritySuiteAccess.client(on, "admin");
  }

  /** A URL with a secret path on a receiver; the path goes to {@link #SECRETS}. */
  private static String secretUrl(FakeWebhookReceiver on) {
    String path = token();
    SECRETS.add(path);
    return "https://127.0.0.1:" + on.port() + "/hook/" + path;
  }

  static Map<String, Object> teamsBody(String url) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "teams");
    b.put("name", "sec-teams-" + System.nanoTime());
    b.put("target", url);
    return b;
  }

  static Map<String, Object> telegramBody(String apiBase) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "telegram");
    b.put("name", "sec-telegram-" + System.nanoTime());
    b.put("secret", botToken);
    b.put("chat_id", "-100777");
    b.put("api_base", apiBase);
    return b;
  }

  static Map<String, Object> templateBody(String url) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "webhook_template");
    b.put("name", "sec-relay-" + System.nanoTime());
    b.put("target", url);
    b.put("content_type", "json");
    b.put(
        "headers",
        List.of(
            Map.of("name", "Authorization", "value", "Bearer " + headerSecret, "secret", true)));
    b.put("body_template", "{\"text\":\"{{title}}\"}");
    return b;
  }

  static Map<String, Object> snmpBody(String host, String version) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "snmp_trap");
    b.put("name", "sec-ems-" + version + "-" + System.nanoTime());
    b.put("host", host);
    b.put("port", ems == null ? 162 : ems.port());
    b.put("version", version);
    if (version.equals("v2c")) {
      b.put("community", community);
    } else {
      b.put("user", "argos");
      b.put("auth_passphrase", authPass);
      b.put("priv_passphrase", privPass);
    }
    return b;
  }

  private static String create(ArgosTestServer on, Map<String, Object> body) {
    ApiResponse r = admin(on).post("/api/v1/alerts/channels", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    for (String secret : SECRETS) {
      assertThat(r.body()).as("create answer").doesNotContain(secret);
    }
    return r.json().path("data").path("channel").path("channel_id").asString();
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-124c the channel opens no SNMP socket before it sends, then one ephemeral sending"
          + " socket only")
  void noSocketBeforeSend() {
    assertThat(server.bean(TrapSender.class).localPort()).isEqualTo(-1);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-121a,b planted URL path, bot token, community, v3 passphrases and secret header:"
          + " absent from PostgreSQL and every API answer; GET shows masks and settings only")
  void secretsAtRest() throws Exception {
    IDS.put("teams", create(server, teamsBody(secretUrl(teams))));
    IDS.put("telegram", create(server, telegramBody("https://127.0.0.1:" + telegram.port())));
    IDS.put("relay", create(server, templateBody(secretUrl(relay))));
    IDS.put("v2c", create(server, snmpBody("127.0.0.1", "v2c")));
    IDS.put("v3", create(server, snmpBody("127.0.0.1", "v3")));
    // the receiver knows this server's engine (what an EMS operator registers from the screen)
    for (JsonNode c :
        SecuritySuiteAccess.client(server, "viewer")
            .get("/api/v1/alerts/channels")
            .json()
            .path("data")) {
      String engine = c.path("settings").path("local_engine_id").asString("");
      if (!engine.isEmpty()) {
        ems.v3UserFor(engine, "argos", "sha256", authPass, "aes128", privPass);
        break;
      }
    }
    for (String id : IDS.values()) {
      ApiResponse sent = admin(server).post("/api/v1/alerts/channels/" + id + "/test", null);
      assertThat(sent.json().path("data").path("delivered").asBoolean())
          .as(sent.toString())
          .isTrue();
    }
    assertThat(server.bean(TrapSender.class).localPort())
        .as("T-SEC-124c one ephemeral sending socket")
        .isGreaterThan(1024)
        .isNotEqualTo(162);
    String dump = dump(SecuritySuiteAccess.environment());
    for (String secret : SECRETS) {
      assertThat(dump).as("PostgreSQL").doesNotContain(secret);
    }
    ApiResponse list = SecuritySuiteAccess.client(server, "viewer").get("/api/v1/alerts/channels");
    for (String secret : SECRETS) {
      assertThat(list.body()).as("GET /alerts/channels").doesNotContain(secret);
    }
    for (JsonNode c : list.json().path("data")) {
      if (IDS.get("telegram").equals(c.path("channel_id").asString())) {
        assertThat(c.path("target_masked").asString()).isEqualTo("****");
      }
      if (IDS.get("relay").equals(c.path("channel_id").asString())) {
        assertThat(c.path("target_masked").asString()).endsWith("/****");
        assertThat(c.path("settings").path("secret_header_names").toString())
            .isEqualTo("[\"Authorization\"]");
      }
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-121c the stored envelopes decrypt with the master key also as the previous key of a"
          + " rotation, and hold the secrets")
  void envelopesUnderRotation() throws Exception {
    byte[] newKey = new byte[32];
    RANDOM.nextBytes(newKey);
    EnvelopeCipher rotated =
        new EnvelopeCipher(
            new MasterKeyRing(MasterKey.of(newKey), MasterKey.parse(masterKey.hex())));
    Map<String, String> expected =
        Map.of("telegram", botToken, "v2c", community, "v3", privPass, "relay", headerSecret);
    for (Map.Entry<String, String> e : expected.entrySet()) {
      String id = IDS.get(e.getKey());
      String envelope = envelope(id);
      assertThat(envelope).startsWith("v1:" + MasterKey.parse(masterKey.hex()).kid() + ":");
      assertThat(
              rotated.decryptString(
                  envelope, EnvelopeCipher.aad("notification_channels", "config_enc", id)))
          .contains(e.getValue());
    }
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-122a,b failure and retry paths (401, 429, 500, an inform without answer): no secret in"
          + " notification_deliveries, the log or the diagnostic bundle")
  void failurePaths() throws Exception {
    telegram.then(
        401, "{\"ok\":false,\"description\":\"Unauthorized " + botToken + "\"}", Map.of());
    telegram.then(429, "{\"ok\":false,\"parameters\":{\"retry_after\":1}}", Map.of());
    relay.respond(500).body("relay error with " + headerSecret);
    ems.answerInforms(false);
    Map<String, Object> inform = snmpBody("127.0.0.1", "v3");
    inform.put("pdu", "inform");
    String informId = create(server, inform);
    NotificationSink sink = server.bean(NotificationSink.class);
    List<UUID> channels =
        List.of(
            UUID.fromString(IDS.get("telegram")),
            UUID.fromString(IDS.get("relay")),
            UUID.fromString(informId));
    UUID event = UUID.randomUUID();
    for (UUID c : channels) {
      sink.submit(notification(c, UUID.randomUUID()));
    }
    sink.submit(notification(UUID.fromString(IDS.get("telegram")), event));
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .until(() -> finished(channels) >= channels.size());
    String dump = dump(SecuritySuiteAccess.environment());
    for (String secret : SECRETS) {
      assertThat(dump).as("notification_deliveries and the rest").doesNotContain(secret);
    }
    // the diagnostic bundle of argos-admin over the suite's log directory
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    ServerTestEnvironment env = SecuritySuiteAccess.environment();
    Map<String, Object> properties = new LinkedHashMap<>(env.springProperties());
    properties.put("argos.web.public-url", "http://127.0.0.1:8080");
    int code =
        AdminCli.run(
            new String[] {
              "bundle",
              "--since",
              "24h",
              "--out",
              dir.resolve("bundle").toString(),
              "--log-dir",
              SecuritySuiteAccess.logFile().getParent().toString(),
              "--json"
            },
            properties,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    restoreServerLogging();
    assertThat(code).as(err.toString(StandardCharsets.UTF_8)).isZero();
    String file =
        tools.jackson.databind.json.JsonMapper.builder()
            .build()
            .readTree(out.toString(StandardCharsets.UTF_8))
            .path("file")
            .asString();
    String bundle = gunzip(Files.readAllBytes(Path.of(file)));
    for (String secret : SECRETS) {
      assertThat(bundle).as("diagnostic bundle").doesNotContain(secret);
    }
    telegram.respond(200).body("{\"ok\":true}");
    relay.respond(200).body("ok");
    ems.answerInforms(true);
  }

  private static long finished(List<UUID> channels) throws Exception {
    try (Connection c = SecuritySuiteAccess.environment().connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT count(DISTINCT channel_id) FROM argos.notification_deliveries WHERE"
                    + " channel_id = ANY (?) AND status = 'failed'")) {
      ps.setArray(1, c.createArrayOf("uuid", channels.toArray()));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0;
      }
    }
  }

  private static AlertNotification notification(UUID channel, UUID eventId) {
    AlertNotification.Item item =
        new AlertNotification.Item(
            eventId,
            UUID.randomUUID(),
            AlertNotification.Kind.FIRING,
            AlertNotification.Severity.CRITICAL,
            Instant.now(),
            Map.of("app", "shop", "metric", "error_rate", "value", "12"),
            "shop error_rate 12 >= 5");
    return new AlertNotification(
        new AlertNotification.Group(null, null, null, AlertNotification.Severity.CRITICAL),
        AlertNotification.Kind.FIRING,
        List.of(item),
        0,
        "shop: error rate",
        "shop error_rate 12 >= 5",
        AlertNotification.Recipients.of(List.of(channel)),
        List.of(eventId));
  }

  /** The 10 blocked ranges of T-SEC-123a, one address each. */
  private static final String[] BLOCKED = {
    "10.0.0.1",
    "172.16.0.1",
    "192.168.0.1",
    "127.0.0.2",
    "169.254.169.254",
    "100.64.0.1",
    "224.0.0.1",
    "0.0.0.0",
    "[::1]",
    "[fd00::1]"
  };

  @ParameterizedTest(name = "T-SEC-123a {0}: each of the 10 blocked ranges is refused at save")
  @ValueSource(strings = {"teams", "telegram", "webhook_template", "snmp_trap"})
  void blockedRanges(String type) {
    ArgosTestServer strict = SecuritySuiteAccess.server();
    for (String address : BLOCKED) {
      Map<String, Object> body =
          switch (type) {
            case "teams" -> teamsBody("https://" + address + "/w");
            case "telegram" -> telegramBody("https://" + address);
            case "webhook_template" -> templateBody("https://" + address + "/send");
            default -> snmpBody(address.replace("[", "").replace("]", ""), "v2c");
          };
      ApiResponse r = admin(strict).post("/api/v1/alerts/channels", body);
      assertThat(r.status()).as("%s %s: %s", type, address, r).isEqualTo(422);
      assertThat(r.errorCode()).contains("webhook_destination_blocked");
      for (String secret : SECRETS) {
        assertThat(r.body()).doesNotContain(secret);
      }
    }
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SEC-123b the same validation at change, test send and real send: a stored destination"
          + " that is now blocked is refused at each point")
  void fourPoints() throws Exception {
    String id = IDS.get("teams");
    // change
    ApiResponse changed =
        admin(server).put("/api/v1/alerts/channels/" + id, Map.of("target", "https://10.1.1.1/w"));
    assertThat(changed.status()).as(changed.toString()).isEqualTo(422);
    // a destination stored before the rules changed (written past the API, as a restored backup)
    EnvelopeCipher cipher =
        new EnvelopeCipher(new MasterKeyRing(MasterKey.parse(masterKey.hex()), null));
    String sealed =
        cipher.encryptString(
            ChannelConfig.url("https://192.168.10.10/w", false).toJson(),
            EnvelopeCipher.aad("notification_channels", "config_enc", id));
    try (Connection c = SecuritySuiteAccess.environment().connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "UPDATE argos.notification_channels SET config_enc = ? WHERE id = ?")) {
      ps.setBytes(1, sealed.getBytes(StandardCharsets.UTF_8));
      ps.setObject(2, UUID.fromString(id));
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    // test send
    ApiResponse test = admin(server).post("/api/v1/alerts/channels/" + id + "/test", null);
    assertThat(test.status()).as(test.toString()).isEqualTo(422);
    assertThat(test.errorCode()).contains("webhook_destination_blocked");
    // real send
    UUID event = UUID.randomUUID();
    server.bean(NotificationSink.class).submit(notification(UUID.fromString(id), event));
    Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> deliveryError(id, event) != null);
    assertThat(deliveryError(id, event)).isEqualTo("destination_blocked");
  }

  private static String deliveryError(String channel, UUID event) throws Exception {
    try (Connection c = SecuritySuiteAccess.environment().connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT error FROM argos.notification_deliveries WHERE channel_id = ? AND"
                    + " alert_event_id = ? AND status = 'failed'")) {
      ps.setObject(1, UUID.fromString(channel));
      ps.setObject(2, event);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SEC-123c Teams, Telegram and templated webhook: a 3xx answer is not followed, the target"
          + " gets nothing")
  void redirects() {
    stolen.clear();
    String[] ids = {
      create(server, teamsBody("https://127.0.0.1:" + teams.port() + "/r")),
      create(server, telegramBody("https://127.0.0.1:" + telegram.port())),
      create(server, templateBody("https://127.0.0.1:" + relay.port() + "/r"))
    };
    for (FakeWebhookReceiver r : new FakeWebhookReceiver[] {teams, telegram, relay}) {
      r.redirect(stolen.url("/stolen"));
    }
    try {
      for (String id : ids) {
        ApiResponse r = admin(server).post("/api/v1/alerts/channels/" + id + "/test", null);
        assertThat(r.status()).as(r.toString()).isEqualTo(200);
        assertThat(r.json().path("data").path("delivered").asBoolean()).isFalse();
        assertThat(r.json().path("data").path("error").asString()).isEqualTo("redirect");
      }
      assertThat(stolen.requests()).isEmpty();
    } finally {
      teams.respond(202);
      telegram.respond(200).body("{\"ok\":true}");
      relay.respond(200);
    }
  }

  @Test
  @Order(7)
  @DisplayName("T-SEC-123d a template variable in a URL or a header is refused")
  void variablesInDestinations() {
    Map<String, Object> url = templateBody("https://127.0.0.1:" + relay.port() + "/{{app}}");
    ApiResponse r1 = admin(server).post("/api/v1/alerts/channels", url);
    assertThat(r1.status()).isEqualTo(422);
    assertThat(r1.body()).contains("variable_not_allowed");
    Map<String, Object> header = templateBody("https://127.0.0.1:" + relay.port() + "/x");
    header.put("headers", List.of(Map.of("name", "X-To", "value", "{{labels.phone}}")));
    ApiResponse r2 = admin(server).post("/api/v1/alerts/channels", header);
    assertThat(r2.status()).isEqualTo(422);
    assertThat(r2.body()).contains("variable_not_allowed:X-To");
    Map<String, Object> api = telegramBody("https://127.0.0.1:" + telegram.port() + "/{{app}}");
    assertThat(admin(server).post("/api/v1/alerts/channels", api).status()).isEqualTo(422);
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SEC-124a,b MD5, DES and noAuthNoPriv are refused; v2c, SHA-1 and authNoPriv are saved"
          + " with warnings")
  void snmpSecurityLevels() {
    String[][] refused = {
      {"auth_protocol", "md5"}, {"priv_protocol", "des"}, {"security_level", "noAuthNoPriv"}
    };
    for (String[] r : refused) {
      Map<String, Object> b = snmpBody("127.0.0.1", "v3");
      b.put(r[0], r[1]);
      ApiResponse a = admin(server).post("/api/v1/alerts/channels", b);
      assertThat(a.status()).as(a.toString()).isEqualTo(422);
      assertThat(a.json().path("error").path("details").get(0).path("reason").asString())
          .isEqualTo("not_allowed");
    }
    Map<String, Object> sha1 = snmpBody("127.0.0.1", "v3");
    sha1.put("auth_protocol", "sha1");
    sha1.put("security_level", "authNoPriv");
    sha1.remove("priv_passphrase");
    ApiResponse w = admin(server).post("/api/v1/alerts/channels", sha1);
    assertThat(w.status()).as(w.toString()).isEqualTo(201);
    assertThat(w.json().path("data").path("channel").path("warnings").toString())
        .isEqualTo("[\"snmp_sha1\",\"snmp_auth_no_priv\"]");
    ApiResponse v2c = admin(server).post("/api/v1/alerts/channels", snmpBody("127.0.0.1", "v2c"));
    assertThat(v2c.json().path("data").path("channel").path("warnings").toString())
        .isEqualTo("[\"snmp_v2c\"]");
  }

  private static String envelope(String id) throws Exception {
    try (Connection c = SecuritySuiteAccess.environment().connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT config_enc FROM argos.notification_channels WHERE id = ?")) {
      ps.setObject(1, UUID.fromString(id));
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        return new String(rs.getBytes(1), StandardCharsets.UTF_8);
      }
    }
  }

  /** Puts the server's log configuration back after {@code AdminCli.run} (C-226 (11)). */
  private static void restoreServerLogging() {
    org.springframework.boot.logging.LoggingSystem system =
        org.springframework.boot.logging.LoggingSystem.get(
            NewChannelsSecurityTest.class.getClassLoader());
    system.cleanUp();
    system.beforeInitialize();
    system.initialize(
        new org.springframework.boot.logging.LoggingInitializationContext(
            new org.springframework.core.env.StandardEnvironment()),
        "classpath:log4j2-spring.xml",
        null);
  }

  private static String gunzip(byte[] bytes) throws Exception {
    try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }

  /** Every text form of the alerting tables, the audit log and the settings. */
  private static String dump(ServerTestEnvironment env) throws Exception {
    StringBuilder sb = new StringBuilder();
    try (Connection c = env.connect(PgAccount.OWNER);
        Statement s = c.createStatement()) {
      for (String table :
          List.of(
              "notification_channels",
              "webhook_signing_keys",
              "notification_deliveries",
              "audit_logs",
              "settings")) {
        try (ResultSet rs = s.executeQuery("SELECT * FROM argos." + table)) {
          int columns = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            for (int i = 1; i <= columns; i++) {
              Object v = rs.getObject(i);
              if (v instanceof byte[] bytes) {
                sb.append(new String(bytes, StandardCharsets.UTF_8))
                    .append(' ')
                    .append(HexFormat.of().formatHex(bytes));
              } else {
                sb.append(v);
              }
              sb.append('\n');
            }
          }
        }
      }
    }
    return sb.toString();
  }
}
