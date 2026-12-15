/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.alert.TestTls;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.TestCertificates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SV-370 and T-SV-371 (12 §5.14.2, 14 §4.13, ADR-0011 C-315~C-318): the channel API of Teams,
 * Telegram, SNMP trap and templated webhook channels on a real server and PostgreSQL. Destinations
 * are in-process HTTPS receivers on 127.0.0.1, allowed with the common key {@code
 * argos.alert.allow-cidrs}; nothing leaves the machine (no Teams, Telegram or relay is called).
 */
@Tag("integration")
@Tag("req:C-315")
@Tag("req:C-318")
@Tag("req:F-S06")
class ChannelsApiIT {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String PUBLIC_URL = "https://argos.example.test";
  static final String TOKEN = "987654321:AAJ-ChannelsApiIT_bot_token_value_xyz";
  static final String RELAY_SECRET = "relay-secret-ChannelsApiIT-0123";
  static final String COMMUNITY = "community-ChannelsApiIT";
  static final String AUTH_PASS = "auth-pass-ChannelsApiIT";
  static final String PRIV_PASS = "priv-pass-ChannelsApiIT";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver teams;
  private static FakeWebhookReceiver telegram;
  private static FakeWebhookReceiver relay;
  private static ApiTestClient admin;
  private static ApiTestClient operator;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-channels-api-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    teams = FakeWebhookReceiver.https(tls);
    telegram = FakeWebhookReceiver.https(tls).body("{\"ok\":true,\"result\":{}}");
    relay = FakeWebhookReceiver.https(tls).body("{\"code\":\"0000\"}");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.alert.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    p.put("argos.web.public-url", PUBLIC_URL);
    server = ArgosTestServer.start(env, p);
    admin = login(Role.ADMIN);
    operator = login(Role.OPERATOR);
  }

  @AfterAll
  static void stop() {
    for (AutoCloseable c : new AutoCloseable[] {server, teams, telegram, relay, env}) {
      try {
        if (c != null) {
          c.close();
        }
      } catch (Exception e) {
        // closing
      }
    }
  }

  private static ApiTestClient login(Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role);
    // The CSRF filter accepts only argos.web.public-url's origin (16 §7.6); this server's public
    // URL is not its listen address, so the client sends that origin.
    ApiTestClient client = server.client().origin(PUBLIC_URL);
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static String create(Map<String, Object> body) {
    ApiResponse r = admin.post("/api/v1/alerts/channels", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("channel").path("channel_id").asString();
  }

  private static JsonNode listed(String id) {
    ApiResponse r = operator.get("/api/v1/alerts/channels");
    assertThat(r.status()).isEqualTo(200);
    for (JsonNode c : r.json().path("data")) {
      if (c.path("channel_id").asString().equals(id)) {
        return c;
      }
    }
    throw new AssertionError("channel not listed: " + id);
  }

  static Map<String, Object> teamsChannel(String url) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "teams");
    b.put("name", "teams-" + System.nanoTime());
    b.put("target", url);
    return b;
  }

  static Map<String, Object> telegramChannel(String apiBase) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "telegram");
    b.put("name", "telegram-" + System.nanoTime());
    b.put("secret", TOKEN);
    b.put("chat_id", "-1009876543210");
    b.put("api_base", apiBase);
    return b;
  }

  static Map<String, Object> templateChannel(String url) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "webhook_template");
    b.put("name", "relay-" + System.nanoTime());
    b.put("target", url);
    b.put("content_type", "json");
    b.put(
        "headers",
        List.of(
            Map.of("name", "Authorization", "value", "Bearer " + RELAY_SECRET, "secret", true),
            Map.of("name", "X-Sender", "value", "argos", "secret", false)));
    b.put(
        "body_template",
        "{\"to\":\"01000000000\",\"text\":\"[{{severity}}] {{app}} {{text|80}}\"}");
    b.put("success_match", "\"code\":\"0000\"");
    return b;
  }

  static Map<String, Object> snmpChannel(String host, int port) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("type", "snmp_trap");
    b.put("name", "ems-" + System.nanoTime());
    b.put("host", host);
    b.put("port", port);
    b.put("version", "v3");
    b.put("user", "argos");
    b.put("auth_passphrase", AUTH_PASS);
    b.put("priv_passphrase", PRIV_PASS);
    return b;
  }

  @Test
  @DisplayName(
      "T-SV-370a the four types are created, listed with their non-secret settings and masked"
          + " targets; secrets never appear in an answer")
  void createListMasked() {
    String teamsId = create(teamsChannel(teams.url("/workflows/abc?sig=SIGNATURE-XYZ")));
    String telegramId = create(telegramChannel(telegram.url("")));
    String relayId = create(templateChannel(relay.url("/send?apikey=RELAY-KEY-XYZ")));
    String snmpId = create(snmpChannel("127.0.0.1", 16200));

    JsonNode t = listed(teamsId);
    assertThat(t.path("type").asString()).isEqualTo("teams");
    assertThat(t.path("target_masked").asString()).endsWith("/****");
    // the property is always written (14 §4.13 ChannelView); Teams has no settings that are not
    // secret, so it is null
    assertThat(t.path("settings").isNull()).as(t.toString()).isTrue();

    JsonNode tg = listed(telegramId);
    assertThat(tg.path("target_masked").asString()).isEqualTo("****");
    assertThat(tg.path("settings").path("chat_id").asString()).isEqualTo("-1009876543210");
    assertThat(tg.path("settings").path("api_base_host").asString()).isEqualTo("127.0.0.1");
    assertThat(tg.path("settings").path("silent_warn").asBoolean()).isTrue();

    JsonNode r = listed(relayId);
    assertThat(r.path("settings").path("method").asString()).isEqualTo("POST");
    assertThat(r.path("settings").path("content_type").asString()).isEqualTo("json");
    assertThat(r.path("settings").path("header_names").toString())
        .isEqualTo("[\"Authorization\",\"X-Sender\"]");
    assertThat(r.path("settings").path("secret_header_names").toString())
        .isEqualTo("[\"Authorization\"]");
    assertThat(r.path("settings").path("body_template").asString()).contains("{{app}}");

    JsonNode s = listed(snmpId);
    assertThat(s.path("target_masked").asString()).isEqualTo("udp://127.0.0.1:16200");
    assertThat(s.path("settings").path("version").asString()).isEqualTo("v3");
    assertThat(s.path("settings").path("security_level").asString()).isEqualTo("authPriv");
    assertThat(s.path("settings").path("auth_protocol").asString()).isEqualTo("sha256");
    assertThat(s.path("settings").path("priv_protocol").asString()).isEqualTo("aes128");
    assertThat(s.path("settings").path("base_oid").asString()).isEqualTo("1.3.6.1.4.1.32473.1");
    assertThat(s.path("settings").path("local_engine_id").asString()).matches("[0-9a-f]{10,64}");
    assertThat(s.path("warnings")).isEmpty();

    String all = operator.get("/api/v1/alerts/channels").body();
    assertThat(all)
        .doesNotContain(TOKEN)
        .doesNotContain("SIGNATURE-XYZ")
        .doesNotContain("RELAY-KEY-XYZ")
        .doesNotContain(RELAY_SECRET)
        .doesNotContain(AUTH_PASS)
        .doesNotContain(PRIV_PASS);
  }

  @Test
  @DisplayName(
      "T-SV-370a a change keeps what it does not repeat: the bot token and a secret header without"
          + " a value; v2c is saved with a warning")
  void updateKeepsSecrets() {
    String telegramId = create(telegramChannel(telegram.url("")));
    ApiResponse changed =
        admin.put("/api/v1/alerts/channels/" + telegramId, Map.of("chat_id", "@argos_ops"));
    assertThat(changed.status()).as(changed.toString()).isEqualTo(200);
    assertThat(changed.json().path("data").path("settings").path("chat_id").asString())
        .isEqualTo("@argos_ops");
    telegram.clear();
    ApiResponse sent = admin.post("/api/v1/alerts/channels/" + telegramId + "/test", null);
    assertThat(sent.json().path("data").path("delivered").asBoolean()).as(sent.toString()).isTrue();
    FakeWebhookReceiver.Received got = telegram.await(1, Duration.ofSeconds(10)).get(0);
    assertThat(got.path()).isEqualTo("/bot" + TOKEN + "/sendMessage");
    assertThat(JSON.readTree(got.body()).path("chat_id").asString()).isEqualTo("@argos_ops");

    String relayId = create(templateChannel(relay.url("/send")));
    Map<String, Object> headers = new LinkedHashMap<>();
    headers.put(
        "headers",
        List.of(
            Map.of("name", "Authorization", "secret", true),
            Map.of("name", "X-Sender", "value", "argos-2", "secret", false)));
    ApiResponse h = admin.put("/api/v1/alerts/channels/" + relayId, headers);
    assertThat(h.status()).as(h.toString()).isEqualTo(200);
    relay.clear();
    ApiResponse s = admin.post("/api/v1/alerts/channels/" + relayId + "/test", null);
    assertThat(s.json().path("data").path("delivered").asBoolean()).as(s.toString()).isTrue();
    FakeWebhookReceiver.Received req = relay.await(1, Duration.ofSeconds(10)).get(0);
    assertThat(req.header("Authorization")).isEqualTo("Bearer " + RELAY_SECRET);
    assertThat(req.header("X-Sender")).isEqualTo("argos-2");

    Map<String, Object> v2c = new LinkedHashMap<>(snmpChannel("127.0.0.1", 16201));
    v2c.put("version", "v2c");
    v2c.put("community", COMMUNITY);
    v2c.remove("user");
    ApiResponse created = admin.post("/api/v1/alerts/channels", v2c);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    assertThat(created.json().path("data").path("channel").path("warnings").toString())
        .isEqualTo("[\"snmp_v2c\"]");
    assertThat(created.body()).doesNotContain(COMMUNITY);
  }

  private static void changeRefused(
      String id, Map<String, Object> body, String field, String reason) {
    ApiResponse r = admin.put("/api/v1/alerts/channels/" + id, body);
    assertThat(r.status()).as(r.toString()).isEqualTo(422);
    assertThat(r.json().path("error").path("code").asString()).isEqualTo("invalid_request");
    JsonNode d = r.json().path("error").path("details").get(0);
    assertThat(d.path("field").asString()).as(r.toString()).isEqualTo(field);
    assertThat(d.path("reason").asString()).as(r.toString()).isEqualTo(reason);
  }

  @Test
  @Tag("req:C-339")
  @Tag("req:SEC-125")
  @DisplayName(
      "T-SV-734 a destination change drops the stored secret (C-339 (4)): another Telegram"
          + " api_base, templated webhook URL or SNMP port is refused with 422 secret_required"
          + " until the request carries the secret again; the old secret never reaches the new"
          + " destination")
  void destinationChangeNeedsSecret() {
    String telegramId = create(telegramChannel(telegram.url("")));
    changeRefused(telegramId, Map.of("api_base", relay.url("")), "secret", "secret_required");
    String newToken = "123123123:AAJ-ChannelsApiIT_second_token_value";
    ApiResponse moved =
        admin.put(
            "/api/v1/alerts/channels/" + telegramId,
            Map.of("api_base", relay.url(""), "secret", newToken));
    assertThat(moved.status()).as(moved.toString()).isEqualTo(200);
    relay.clear();
    telegram.clear();
    ApiResponse sent = admin.post("/api/v1/alerts/channels/" + telegramId + "/test", null);
    assertThat(sent.status()).as(sent.toString()).isEqualTo(200);
    FakeWebhookReceiver.Received got = relay.await(1, Duration.ofSeconds(10)).get(0);
    assertThat(got.path()).isEqualTo("/bot" + newToken + "/sendMessage");
    assertThat(got.path()).doesNotContain(TOKEN);
    assertThat(telegram.requests()).isEmpty();

    String relayId = create(templateChannel(relay.url("/send")));
    List<Map<String, Object>> repeated =
        List.of(
            Map.of("name", "Authorization", "secret", true),
            Map.of("name", "X-Sender", "value", "argos", "secret", false));
    changeRefused(
        relayId,
        Map.of("target", teams.url("/send"), "headers", repeated),
        "headers",
        "secret_required:Authorization");
    changeRefused(
        relayId, Map.of("target", teams.url("/send")), "headers", "secret_required:Authorization");
    ApiResponse again =
        admin.put(
            "/api/v1/alerts/channels/" + relayId,
            Map.of(
                "target",
                teams.url("/send"),
                "headers",
                List.of(
                    Map.of("name", "Authorization", "value", "Bearer second", "secret", true),
                    Map.of("name", "X-Sender", "value", "argos", "secret", false))));
    assertThat(again.status()).as(again.toString()).isEqualTo(200);
    teams.clear();
    ApiResponse s = admin.post("/api/v1/alerts/channels/" + relayId + "/test", null);
    assertThat(s.status()).as(s.toString()).isEqualTo(200);
    FakeWebhookReceiver.Received req = teams.await(1, Duration.ofSeconds(10)).get(0);
    assertThat(req.header("Authorization")).isEqualTo("Bearer second");

    String snmpId = create(snmpChannel("127.0.0.1", 16203));
    changeRefused(snmpId, Map.of("port", 16204), "auth_passphrase", "secret_required");
    ApiResponse pdu = admin.put("/api/v1/alerts/channels/" + snmpId, Map.of("pdu", "inform"));
    assertThat(pdu.status()).as(pdu.toString()).isEqualTo(200);
    ApiResponse port =
        admin.put(
            "/api/v1/alerts/channels/" + snmpId,
            Map.of("port", 16204, "auth_passphrase", AUTH_PASS, "priv_passphrase", PRIV_PASS));
    assertThat(port.status()).as(port.toString()).isEqualTo(200);
    assertThat(port.body()).doesNotContain(AUTH_PASS).doesNotContain(PRIV_PASS);
  }

  private static void refused(Map<String, Object> body, int status, String field, String reason) {
    ApiResponse r = admin.post("/api/v1/alerts/channels", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(status);
    JsonNode d = r.json().path("error").path("details").get(0);
    assertThat(d.path("field").asString()).as(r.toString()).isEqualTo(field);
    assertThat(d.path("reason").asString()).as(r.toString()).isEqualTo(reason);
  }

  @Test
  @DisplayName(
      "T-SV-370b 422 detail codes: template format and variables, headers, weak SNMP, base OID,"
          + " chat id, a variable in a URL, a blocked destination")
  void detailCodes() {
    Map<String, Object> t = templateChannel(relay.url("/send"));
    t.put("body_template", "{\"n\": {{value}} }");
    refused(t, 422, "body_template", "variable_outside_string");
    t.put("body_template", "{\"n\": \"{{value}}\"");
    refused(t, 422, "body_template", "invalid_json");
    t.put("body_template", "{\"n\": \"{{sql}}\"}");
    refused(t, 422, "body_template", "unknown_variable:sql");
    t.put("body_template", "{\"n\": \"{{#if app}}\"}");
    refused(t, 422, "body_template", "invalid_syntax");
    t.put("body_template", "{\"n\": \"{{app}}\"}");
    t.put("headers", List.of(Map.of("name", "Host", "value", "evil.test")));
    refused(t, 422, "headers", "forbidden_name:Host");
    t.put("headers", List.of(Map.of("name", "X-To", "value", "{{app}}")));
    refused(t, 422, "headers", "variable_not_allowed:X-To");
    t.remove("headers");
    t.put("target", relay.url("/send/{{app}}"));
    refused(t, 422, "target", "variable_not_allowed");

    Map<String, Object> s = snmpChannel("127.0.0.1", 16202);
    s.put("auth_protocol", "md5");
    refused(s, 422, "auth_protocol", "not_allowed");
    s.put("auth_protocol", "sha256");
    s.put("priv_protocol", "des");
    refused(s, 422, "priv_protocol", "not_allowed");
    s.put("priv_protocol", "aes128");
    s.put("security_level", "noAuthNoPriv");
    refused(s, 422, "security_level", "not_allowed");
    s.put("security_level", "authPriv");
    s.put("base_oid", "1.3.6.1.2.1.1");
    refused(s, 422, "base_oid", "invalid");
    s.put("base_oid", "1.3.6.1.4.1.32473.1");
    s.put("host", "10.20.30.40");
    refused(s, 422, "host", "private");

    Map<String, Object> g = telegramChannel(telegram.url(""));
    g.put("chat_id", "not a chat");
    refused(g, 422, "chat_id", "invalid");
    g.put("chat_id", "-100");
    g.put("api_base", "https://169.254.169.254");
    refused(g, 422, "api_base", "link_local");

    refused(teamsChannel("http://127.0.0.1:1/x"), 422, "target", "scheme");
  }

  @Test
  @DisplayName("T-SV-370c a test send uses the fixed sample values in each type's real format")
  void testSendSample() {
    String teamsId = create(teamsChannel(teams.url("/w")));
    String telegramId = create(telegramChannel(telegram.url("")));
    String relayId = create(templateChannel(relay.url("/send")));
    teams.clear();
    telegram.clear();
    relay.clear();
    for (String id : List.of(teamsId, telegramId, relayId)) {
      ApiResponse r = admin.post("/api/v1/alerts/channels/" + id + "/test", null);
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      assertThat(r.json().path("data").path("delivered").asBoolean()).as(r.toString()).isTrue();
    }
    JsonNode card = JSON.readTree(teams.await(1, Duration.ofSeconds(10)).get(0).body());
    assertThat(card.toString()).contains("AdaptiveCard");
    // card text is plain: the Markdown characters Teams interprets are escaped (16 §8.8)
    JsonNode facts = card.path("attachments").get(0).path("content").path("body").get(1);
    assertThat(facts.path("type").asString()).isEqualTo("FactSet");
    assertThat(facts.path("facts").get(0).path("title").asString()).isEqualTo("Application");
    assertThat(facts.path("facts").get(0).path("value").asString()).isEqualTo("sample\\-app");
    assertThat(
            card.path("attachments")
                .get(0)
                .path("content")
                .path("body")
                .get(0)
                .path("color")
                .asString())
        .isEqualTo("Accent");
    String text =
        JSON.readTree(telegram.await(1, Duration.ofSeconds(10)).get(0).body())
            .path("text")
            .asString();
    assertThat(text).startsWith("Argos test notification").contains("sample-app-1");
    JsonNode relayed = JSON.readTree(relay.await(1, Duration.ofSeconds(10)).get(0).body());
    assertThat(relayed.path("text").asString()).startsWith("[warn] sample-app Sample alert rule");
  }

  @Test
  @DisplayName(
      "T-SV-370d an unknown type (script included) is refused with 422 and nothing is stored")
  void unknownType() {
    for (String type : List.of("script", "sms", "pagerduty")) {
      Map<String, Object> b = new LinkedHashMap<>();
      b.put("type", type);
      b.put("name", "x-" + type);
      b.put("target", "/bin/sh -c id");
      refused(b, 422, "type", "invalid");
    }
    assertThat(operator.get("/api/v1/alerts/channels").body()).doesNotContain("/bin/sh");
  }

  @Test
  @DisplayName(
      "T-SV-371a template-preview renders with the sample values and sends nothing; the save"
          + " check applies")
  void preview() {
    relay.clear();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("content_type", "form");
    body.put("body_template", "to=010&msg={{app}}%20{{value|4}}");
    ApiResponse r = admin.post("/api/v1/alerts/channels/template-preview", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    assertThat(r.json().path("data").path("rendered").asString())
        .isEqualTo("to=010&msg=sample-app%201520");
    assertThat(r.json().path("data").path("content_type").asString()).isEqualTo("form");
    assertThat(r.json().path("data").path("bytes").asInt()).isEqualTo(28);
    body.put("body_template", "to=010&msg={{password}}");
    ApiResponse bad = admin.post("/api/v1/alerts/channels/template-preview", body);
    assertThat(bad.status()).isEqualTo(422);
    assertThat(relay.requests()).isEmpty();
    assertThat(teams.requests().stream().noneMatch(x -> x.bodyText().contains("sample-app%20")))
        .isTrue();
  }

  @Test
  @DisplayName("T-SV-371b template-preview is for administrators only")
  void previewAdminOnly() {
    Map<String, Object> body = Map.of("content_type", "text", "body_template", "{{app}}");
    assertThat(operator.post("/api/v1/alerts/channels/template-preview", body).status())
        .isEqualTo(403);
  }
}
