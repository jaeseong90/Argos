/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Settings of the channel types of C-315~C-318 (14 §4.13 detail codes, 16 §8.7 SNMP rules). */
@Tag("req:C-315")
@Tag("req:SEC-126")
class ChannelSettingsTest {

  private final FakeWebhookReceiver receiver = FakeWebhookReceiver.http();
  private final DestinationValidator validator = NewChannelFixtures.pinningTo(receiver);
  private final ChannelSettings settings = new ChannelSettings(validator);

  ChannelSettingsTest() {
    when(validator.validateUdp(anyString(), anyInt()))
        .thenAnswer(
            inv ->
                new UdpDestination(
                    inv.getArgument(0, String.class).toLowerCase(java.util.Locale.ROOT),
                    inv.getArgument(1),
                    List.of(InetAddress.getLoopbackAddress()),
                    InetAddress.getLoopbackAddress()));
  }

  @AfterEach
  void close() {
    receiver.close();
  }

  /** An SNMP input; the arguments after version are v3 fields. */
  private static ChannelInput snmp(
      String version,
      String community,
      String user,
      String level,
      String auth,
      String authPass,
      String priv,
      String privPass,
      String baseOid) {
    return new ChannelInput(
        null,
        null,
        null,
        null,
        null,
        null,
        "EMS.example.test",
        null,
        version,
        null,
        community,
        user,
        level,
        auth,
        authPass,
        priv,
        privPass,
        null,
        baseOid,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static ErrorBody.Detail detail(ApiException e) {
    return e.details().get(0);
  }

  private void refused(ChannelInput in, ErrorCode code, String field, String reason) {
    assertThatThrownBy(() -> settings.snmp(in, null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(code);
              assertThat(detail(e)).isEqualTo(new ErrorBody.Detail(field, reason));
            });
  }

  @Test
  @DisplayName(
      "T-SEC-124 SNMPv3 defaults to authPriv, sha256 and aes128; port 162, PDU trap, the"
          + " documentation base OID")
  void v3Defaults() {
    ChannelSettings.Parsed p =
        settings.snmp(
            snmp("v3", null, "argos", null, null, "authpass1", null, "privpass1", null), null);
    ChannelConfig.Snmp s = p.config().snmp();
    assertThat(s.securityLevel()).isEqualTo("authPriv");
    assertThat(s.authProtocol()).isEqualTo("sha256");
    assertThat(s.privProtocol()).isEqualTo("aes128");
    assertThat(s.port()).isEqualTo(162);
    assertThat(s.pdu()).isEqualTo("trap");
    assertThat(s.host()).isEqualTo("ems.example.test");
    assertThat(s.baseOid()).isEqualTo(SnmpTrapOids.DEFAULT_BASE_OID);
    assertThat(p.warnings()).isEmpty();
  }

  @Test
  @DisplayName("T-SEC-124a MD5, DES and noAuthNoPriv are refused with 422 not_allowed")
  void weakRefused() {
    ErrorCode c = ErrorCode.CHANNEL_SETTING_INVALID;
    refused(
        snmp("v3", null, "u", null, "md5", "authpass1", null, "privpass1", null),
        c,
        "auth_protocol",
        "not_allowed");
    refused(
        snmp("v3", null, "u", null, null, "authpass1", "des", "privpass1", null),
        c,
        "priv_protocol",
        "not_allowed");
    refused(
        snmp("v3", null, "u", "noAuthNoPriv", null, null, null, null, null),
        c,
        "security_level",
        "not_allowed");
    refused(
        snmp("v3", null, "u", null, null, "short", null, "privpass1", null),
        c,
        "auth_passphrase",
        "too_short");
    refused(
        snmp("v3", null, "u", null, null, "authpass1", null, null, null),
        ErrorCode.INVALID_REQUEST,
        "priv_passphrase",
        "required");
    refused(
        snmp("v2c", "public", null, null, null, null, null, null, "1.3.6.1.2.1"),
        c,
        "base_oid",
        "invalid");
    refused(
        snmp("v1", "public", null, null, null, null, null, null, null), c, "version", "invalid");
  }

  @Test
  @DisplayName("T-SEC-124b v2c, SHA-1 and authNoPriv are saved with warnings")
  void warned() {
    assertThat(
            settings
                .snmp(snmp("v2c", "public", null, null, null, null, null, null, null), null)
                .warnings())
        .containsExactly("snmp_v2c");
    assertThat(
            settings
                .snmp(
                    snmp("v3", null, "u", "authNoPriv", "sha1", "authpass1", null, null, null),
                    null)
                .warnings())
        .containsExactly("snmp_sha1", "snmp_auth_no_priv");
  }

  /** An input of the given fields; every other field is absent (a change keeps it). */
  private static ChannelInput change(java.util.Map<String, Object> f) {
    return new ChannelInput(
        (String) f.get("target"),
        (String) f.get("secret"),
        (Boolean) f.get("allow_http"),
        (String) f.get("chat_id"),
        (String) f.get("api_base"),
        (Boolean) f.get("silent_warn"),
        (String) f.get("host"),
        (Integer) f.get("port"),
        (String) f.get("version"),
        (String) f.get("pdu"),
        (String) f.get("community"),
        (String) f.get("user"),
        (String) f.get("security_level"),
        (String) f.get("auth_protocol"),
        (String) f.get("auth_passphrase"),
        (String) f.get("priv_protocol"),
        (String) f.get("priv_passphrase"),
        (String) f.get("context_name"),
        (String) f.get("base_oid"),
        (String) f.get("method"),
        (String) f.get("content_type"),
        castHeaders(f.get("headers")),
        (String) f.get("body_template"),
        (Boolean) f.get("per_item"),
        (String) f.get("success_match"),
        (Boolean) f.get("sign"));
  }

  @SuppressWarnings("unchecked")
  private static List<ChannelInput.HeaderInput> castHeaders(Object o) {
    return (List<ChannelInput.HeaderInput>) o;
  }

  private static void secretRequired(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String field, String reason) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.CHANNEL_SETTING_INVALID);
              assertThat(e.errorCode().status()).isEqualTo(422);
              assertThat(detail(e)).isEqualTo(new ErrorBody.Detail(field, reason));
            });
  }

  @Test
  @Tag("req:C-339")
  @DisplayName(
      "T-SV-731 SNMP (C-339 (4)): a PDU or base OID change keeps the passphrases; a new receiver"
          + " port or host drops them (422 secret_required) until the request carries them again;"
          + " another version needs them anew")
  void changeKeepsSecrets() {
    ChannelConfig current =
        settings
            .snmp(snmp("v3", null, "u", null, null, "authpass1", null, "privpass1", null), null)
            .config();
    ChannelConfig.Snmp kept =
        settings
            .snmp(change(java.util.Map.of("pdu", "inform", "base_oid", "1.3.6.1.4.1.99")), current)
            .config()
            .snmp();
    assertThat(kept.pdu()).isEqualTo("inform");
    assertThat(kept.authPassphrase()).isEqualTo("authpass1");
    assertThat(kept.privPassphrase()).isEqualTo("privpass1");
    // the same host in another case is the same receiver
    ChannelConfig.Snmp sameHost =
        settings
            .snmp(change(java.util.Map.of("host", "ems.EXAMPLE.test", "port", 162)), current)
            .config()
            .snmp();
    assertThat(sameHost.authPassphrase()).isEqualTo("authpass1");
    secretRequired(
        () -> settings.snmp(change(java.util.Map.of("port", 1162)), current),
        "auth_passphrase",
        "secret_required");
    secretRequired(
        () -> settings.snmp(change(java.util.Map.of("host", "collector.evil.test")), current),
        "auth_passphrase",
        "secret_required");
    secretRequired(
        () ->
            settings.snmp(
                change(
                    java.util.Map.of("host", "collector.evil.test", "auth_passphrase", "x1234567")),
                current),
        "priv_passphrase",
        "secret_required");
    ChannelConfig.Snmp moved =
        settings
            .snmp(
                change(
                    java.util.Map.of(
                        "port",
                        1162,
                        "auth_passphrase",
                        "authpass2",
                        "priv_passphrase",
                        "privpass2")),
                current)
            .config()
            .snmp();
    assertThat(moved.port()).isEqualTo(1162);
    assertThat(moved.authPassphrase()).isEqualTo("authpass2");
    assertThat(moved.privPassphrase()).isEqualTo("privpass2");
    assertThat(moved.user()).isEqualTo("u");
    ChannelInput toV2c = change(java.util.Map.of("version", "v2c"));
    assertThatThrownBy(() -> settings.snmp(toV2c, current))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(detail(e)).isEqualTo(new ErrorBody.Detail("community", "required")));
    ChannelConfig v2c =
        settings
            .snmp(snmp("v2c", "s3cret-community", null, null, null, null, null, null, null), null)
            .config();
    assertThat(
            settings
                .snmp(change(java.util.Map.of("pdu", "inform")), v2c)
                .config()
                .snmp()
                .community())
        .isEqualTo("s3cret-community");
    secretRequired(
        () -> settings.snmp(change(java.util.Map.of("host", "10.9.9.9")), v2c),
        "community",
        "secret_required");
    assertThat(
            settings
                .snmp(change(java.util.Map.of("host", "10.9.9.9", "community", "other")), v2c)
                .config()
                .snmp()
                .community())
        .isEqualTo("other");
  }

  @Test
  @Tag("req:C-339")
  @DisplayName(
      "T-SV-730 Telegram (C-339 (4)): a chat change keeps the bot token; another api_base drops it"
          + " (422 secret_required) until the token is given again; a trailing slash or the case of"
          + " the host is the same address")
  void telegramApiBaseDropsToken() {
    ChannelConfig created =
        settings
            .telegram(
                change(java.util.Map.of("secret", TelegramChannelTest.TOKEN, "chat_id", "-1001")),
                null)
            .config();
    assertThat(
            settings
                .telegram(
                    change(java.util.Map.of("api_base", "https://API.telegram.org/")), created)
                .config()
                .telegram()
                .botToken())
        .isEqualTo(TelegramChannelTest.TOKEN);
    secretRequired(
        () ->
            settings.telegram(
                change(java.util.Map.of("api_base", "https://bot-relay.example.test")), created),
        "secret",
        "secret_required");
    secretRequired(
        () ->
            settings.telegram(
                change(java.util.Map.of("api_base", "https://api.telegram.org/other")), created),
        "secret",
        "secret_required");
    String other = "987654321:AAbbccddeeffgghhiijjkkllmmnnooppqqr";
    ChannelConfig.Telegram moved =
        settings
            .telegram(
                change(
                    java.util.Map.of(
                        "api_base", "https://bot-relay.example.test", "secret", other)),
                created)
            .config()
            .telegram();
    assertThat(moved.apiBase()).isEqualTo("https://bot-relay.example.test");
    assertThat(moved.botToken()).isEqualTo(other);
  }

  @Test
  @Tag("req:C-339")
  @DisplayName(
      "T-SV-732 templated webhook (C-339 (4)): the same URL keeps the secret header values; another"
          + " URL drops them (422 headers secret_required:<name>) whether the headers are repeated"
          + " without the value or left out; with the values given again it saves, plain headers"
          + " kept")
  void templateUrlDropsSecretHeaders() {
    List<ChannelInput.HeaderInput> headers =
        List.of(
            new ChannelInput.HeaderInput("Authorization", "Bearer s3cret", true),
            new ChannelInput.HeaderInput("X-Team", "ops", false));
    ChannelConfig created =
        settings.template(TemplatedWebhookChannelTest.input(headers), null).config();
    List<ChannelInput.HeaderInput> repeated =
        List.of(
            new ChannelInput.HeaderInput("Authorization", null, true),
            new ChannelInput.HeaderInput("X-Team", "ops", false));
    ChannelConfig same =
        settings
            .template(
                change(
                    java.util.Map.of(
                        "target", "https://RELAY.example.test:443/send/", "headers", repeated)),
                created)
            .config();
    assertThat(same.template().headers().get(0).value()).isEqualTo("Bearer s3cret");
    secretRequired(
        () ->
            settings.template(
                change(
                    java.util.Map.of(
                        "target", "https://collector.evil.test/send", "headers", repeated)),
                created),
        "headers",
        "secret_required:Authorization");
    secretRequired(
        () ->
            settings.template(
                change(java.util.Map.of("target", "https://relay.example.test/send?t=2")), created),
        "headers",
        "secret_required:Authorization");
    ChannelConfig moved =
        settings
            .template(
                change(
                    java.util.Map.of(
                        "target",
                        "https://relay2.example.test/send",
                        "headers",
                        List.of(
                            new ChannelInput.HeaderInput("Authorization", "Bearer n3w", true),
                            new ChannelInput.HeaderInput("X-Team", "ops", false)))),
                created)
            .config();
    assertThat(moved.url()).isEqualTo("https://relay2.example.test/send");
    assertThat(moved.template().headers())
        .extracting(ChannelConfig.Header::value)
        .containsExactly("Bearer n3w", "ops");
    // without secret headers a new URL needs nothing again
    ChannelConfig plain =
        settings
            .template(
                TemplatedWebhookChannelTest.input(
                    List.of(new ChannelInput.HeaderInput("X-Team", "ops", false))),
                null)
            .config();
    assertThat(
            settings
                .template(
                    change(java.util.Map.of("target", "https://relay2.example.test/send")), plain)
                .config()
                .template()
                .headers())
        .extracting(ChannelConfig.Header::value)
        .containsExactly("ops");
  }

  @Test
  @Tag("req:C-339")
  @DisplayName(
      "T-SV-733 same destination (C-339 (4)): scheme and host case, a default port and a trailing"
          + " slash are the same; another host, port, path, query, scheme or user part is not")
  void sameDestination() {
    assertThat(
            ChannelSettings.sameDestination(
                "https://api.telegram.org", "HTTPS://API.Telegram.org:443/"))
        .isTrue();
    assertThat(ChannelSettings.sameDestination("http://a.test/x", "http://a.test:80/x/")).isTrue();
    assertThat(ChannelSettings.sameDestination("https://a.test/x", "https://b.test/x")).isFalse();
    assertThat(ChannelSettings.sameDestination("https://a.test/x", "https://a.test:8443/x"))
        .isFalse();
    assertThat(ChannelSettings.sameDestination("https://a.test/x", "https://a.test/y")).isFalse();
    assertThat(ChannelSettings.sameDestination("https://a.test/x?t=1", "https://a.test/x?t=2"))
        .isFalse();
    assertThat(ChannelSettings.sameDestination("https://a.test/x", "http://a.test/x")).isFalse();
    assertThat(ChannelSettings.sameDestination("https://a.test/x", "https://u@a.test/x")).isFalse();
    assertThat(ChannelSettings.sameDestination("https://a.test/x", "not a url")).isFalse();
    assertThat(ChannelSettings.sameDestination(null, "https://a.test")).isFalse();
  }

  @Test
  @DisplayName(
      "Telegram: a token of the bot form and a chat id or @channel; the token kept on a change")
  void telegram() {
    ChannelInput bad =
        new ChannelInput(
            null,
            "not-a-token",
            null,
            "-100123",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    assertThatThrownBy(() -> settings.telegram(bad, null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(detail(e)).isEqualTo(new ErrorBody.Detail("secret", "invalid")));
    ChannelInput badChat =
        new ChannelInput(
            null,
            TelegramChannelTest.TOKEN,
            null,
            "chat name",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    assertThatThrownBy(() -> settings.telegram(badChat, null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(detail(e)).isEqualTo(new ErrorBody.Detail("chat_id", "invalid")));
    ChannelInput ok =
        new ChannelInput(
            null,
            TelegramChannelTest.TOKEN,
            null,
            "@ops_alerts",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    ChannelConfig created = settings.telegram(ok, null).config();
    assertThat(created.telegram().apiBase()).isEqualTo("https://api.telegram.org");
    assertThat(created.telegram().silentWarn()).isTrue();
    ChannelInput chatOnly =
        new ChannelInput(
            null, null, null, "-1001", null, false, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null);
    ChannelConfig.Telegram changed = settings.telegram(chatOnly, created).config().telegram();
    assertThat(changed.botToken()).isEqualTo(TelegramChannelTest.TOKEN);
    assertThat(changed.chatId()).isEqualTo("-1001");
    assertThat(changed.silentWarn()).isFalse();
  }

  @Test
  @DisplayName("T-SEC-123d no variable in a URL or an API address; Teams takes no allow_http")
  void noVariablesInDestinations() {
    ChannelInput url = TemplatedWebhookChannelTest.input(List.of());
    ChannelInput withVar =
        new ChannelInput(
            "https://relay.example.test/{{app}}",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            "POST",
            "json",
            null,
            url.bodyTemplate(),
            null,
            null,
            null);
    assertThatThrownBy(() -> settings.template(withVar, null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e ->
                assertThat(detail(e))
                    .isEqualTo(new ErrorBody.Detail("target", "variable_not_allowed")));
    ChannelInput teams = ChannelInput.basic("https://x.example.test/w", null, true);
    assertThatThrownBy(() -> settings.teams(teams, null))
        .isInstanceOfSatisfying(
            ApiException.class,
            e ->
                assertThat(detail(e))
                    .isEqualTo(new ErrorBody.Detail("allow_http", "not_supported")));
  }
}
