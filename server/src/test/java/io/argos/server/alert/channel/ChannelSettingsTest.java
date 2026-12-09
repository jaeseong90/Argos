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

  @Test
  @DisplayName("a change keeps the passphrases it does not repeat; another version needs them anew")
  void changeKeepsSecrets() {
    ChannelConfig current =
        settings
            .snmp(snmp("v3", null, "u", null, null, "authpass1", null, "privpass1", null), null)
            .config();
    ChannelInput portOnly =
        new ChannelInput(
            null, null, null, null, null, null, null, 1162, null, "inform", null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null);
    ChannelConfig.Snmp changed = settings.snmp(portOnly, current).config().snmp();
    assertThat(changed.port()).isEqualTo(1162);
    assertThat(changed.pdu()).isEqualTo("inform");
    assertThat(changed.authPassphrase()).isEqualTo("authpass1");
    assertThat(changed.privPassphrase()).isEqualTo("privpass1");
    ChannelInput toV2c =
        new ChannelInput(
            null, null, null, null, null, null, null, null, "v2c", null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null);
    assertThatThrownBy(() -> settings.snmp(toV2c, current))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(detail(e)).isEqualTo(new ErrorBody.Detail("community", "required")));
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
