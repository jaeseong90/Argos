/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.channels;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.channel.ChannelInput;
import io.argos.server.alert.channel.ChannelService;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Request and response bodies of {@code /alerts/channels*} (14 §4.13). Field names are the API's
 * snake_case, times ISO-8601 UTC in milliseconds (14 §2.4). A channel's target is always masked in
 * a response (SEC-52); a signing secret appears once, in the response that created it. Request and
 * response records are separate (a component schema is either a request or a response).
 */
final class ChannelDtos {

  private ChannelDtos() {}

  static Instant millis(Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }

  /** A channel (14 §4.13 {@code GET /alerts/channels} item). */
  record ChannelView(
      @JsonProperty("channel_id") String channelId,
      @Schema(
              allowableValues = {
                "email",
                "slack",
                "webhook",
                "teams",
                "telegram",
                "snmp_trap",
                "webhook_template"
              })
          String type,
      @ArgosUntrusted String name,
      @Schema(description = "The URL (scheme, host and port, rest ****) or masked recipients")
          @JsonProperty("target_masked")
          String targetMasked,
      boolean enabled,
      @Schema(allowableValues = {"ok", "failing"}) String status,
      @JsonProperty("last_success_at") @Nullable Instant lastSuccessAt,
      @JsonProperty("last_failure_at") @Nullable Instant lastFailureAt,
      @JsonProperty("consecutive_failures") int consecutiveFailures,
      @JsonProperty("signing_enabled") boolean signingEnabled,
      @JsonProperty("allow_http") boolean allowHttp,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt,
      @Schema(
              description =
                  "The settings that are not secret (teams has none, email, slack and webhook have"
                      + " none; C-315)")
          @Nullable ChannelSettingsView settings,
      @Schema(
              description =
                  "Save warnings: snmp_v2c (the community travels in clear text), snmp_sha1,"
                      + " snmp_auth_no_priv (16 §8.7)")
          List<String> warnings) {

    static ChannelView of(ChannelService.Summary s) {
      return new ChannelView(
          s.id().toString(),
          s.type().wire(),
          s.name(),
          s.targetMasked(),
          s.enabled(),
          s.status(),
          millis(s.lastSuccessAt()),
          millis(s.lastFailureAt()),
          s.consecutiveFailures(),
          s.signingEnabled(),
          s.allowHttp(),
          millis(s.createdAt()),
          millis(s.updatedAt()),
          ChannelSettingsView.of(s.settings()),
          s.warnings());
    }
  }

  /**
   * The settings of a channel of ADR-0011 C-315 that are not secret (14 §4.13 {@code settings}):
   * Telegram {@code chat_id}, {@code api_base_host}, {@code silent_warn}; SNMP trap {@code host} to
   * {@code base_oid} and this server's {@code local_engine_id}; templated webhook {@code method} to
   * {@code sign}. Fields of other types are absent, so the object has no property that is always
   * written (OpenApiLint REQUIRED_EXEMPT). {@code host} and {@code version} are operator input, not
   * collected data, but carry {@code x-argos-untrusted} like every property of those names (14
   * §2.10): the screen shows them as text only either way.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  record ChannelSettingsView(
      @JsonProperty("chat_id") @ArgosUntrusted @Nullable String chatId,
      @JsonProperty("api_base_host") @Nullable String apiBaseHost,
      @JsonProperty("silent_warn") @Nullable Boolean silentWarn,
      @ArgosUntrusted @Nullable String host,
      @Nullable Integer port,
      @Schema(allowableValues = {"v2c", "v3"}) @ArgosUntrusted @Nullable String version,
      @Schema(allowableValues = {"trap", "inform"}) @Nullable String pdu,
      @JsonProperty("security_level") @Schema(allowableValues = {"authPriv", "authNoPriv"})
          @Nullable String securityLevel,
      @JsonProperty("auth_protocol")
          @Schema(allowableValues = {"sha1", "sha224", "sha256", "sha384", "sha512"})
          @Nullable String authProtocol,
      @JsonProperty("priv_protocol")
          @Schema(
              allowableValues = {
                "aes128",
                "aes192-blumenthal",
                "aes256-blumenthal",
                "aes192-cisco",
                "aes256-cisco"
              })
          @Nullable String privProtocol,
      @ArgosUntrusted @Nullable String user,
      @JsonProperty("context_name") @Nullable String contextName,
      @JsonProperty("base_oid") @Nullable String baseOid,
      @Schema(description = "This server's SNMP engine ID (hex), for the receiver's user table")
          @JsonProperty("local_engine_id")
          @Nullable String localEngineId,
      @Schema(allowableValues = {"POST", "PUT"}) @Nullable String method,
      @JsonProperty("content_type") @Schema(allowableValues = {"json", "form", "text"})
          @Nullable String contentType,
      @JsonProperty("per_item") @Nullable Boolean perItem,
      @JsonProperty("header_names") @ArgosUntrusted @Nullable List<String> headerNames,
      @Schema(description = "The headers whose value is a secret (shown as ****)")
          @JsonProperty("secret_header_names")
          @ArgosUntrusted
          @Nullable List<String> secretHeaderNames,
      @JsonProperty("body_template") @ArgosUntrusted @Nullable String bodyTemplate,
      @JsonProperty("success_match") @ArgosUntrusted @Nullable String successMatch,
      @Nullable Boolean sign) {

    static ChannelSettingsView of(JsonNode node) {
      if (node == null || !node.isObject()) {
        return null;
      }
      return new ChannelSettingsView(
          text(node, "chat_id"),
          text(node, "api_base_host"),
          bool(node, "silent_warn"),
          text(node, "host"),
          node.path("port").isIntegralNumber() ? node.path("port").asInt() : null,
          text(node, "version"),
          text(node, "pdu"),
          text(node, "security_level"),
          text(node, "auth_protocol"),
          text(node, "priv_protocol"),
          text(node, "user"),
          text(node, "context_name"),
          text(node, "base_oid"),
          text(node, "local_engine_id"),
          text(node, "method"),
          text(node, "content_type"),
          bool(node, "per_item"),
          list(node, "header_names"),
          list(node, "secret_header_names"),
          text(node, "body_template"),
          text(node, "success_match"),
          bool(node, "sign"));
    }

    private static String text(JsonNode node, String name) {
      JsonNode v = node.path(name);
      return v.isString() ? v.asString() : null;
    }

    private static Boolean bool(JsonNode node, String name) {
      JsonNode v = node.path(name);
      return v.isBoolean() ? v.asBoolean() : null;
    }

    private static List<String> list(JsonNode node, String name) {
      JsonNode v = node.path(name);
      if (!v.isArray()) {
        return null;
      }
      List<String> out = new ArrayList<>();
      v.forEach(e -> out.add(e.asString()));
      return out;
    }
  }

  /** A header of a templated webhook in a request. */
  record ChannelHeaderRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, pattern = "[A-Za-z0-9-]{1,64}") String name,
      @Schema(
              description =
                  "The value (at most 1 KiB of printable ASCII, no template variables). On a"
                      + " change, a secret header without a value keeps its stored value")
          @Sensitive
          @Nullable String value,
      @Schema(description = "Store the value as a secret (shown as ****)")
          @Nullable Boolean secret) {

    @Override
    public String toString() {
      return "ChannelHeaderRequest[" + name + "]";
    }

    ChannelInput.HeaderInput input() {
      return new ChannelInput.HeaderInput(name, value, secret);
    }
  }

  /**
   * {@code POST /alerts/channels} (14 §4.13). The fields after {@code allow_http} belong to the
   * types of ADR-0011 C-315~C-318 (12 §5.14.2); a field of another type is refused.
   */
  record CreateChannelRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {
                "email",
                "slack",
                "webhook",
                "teams",
                "telegram",
                "snmp_trap",
                "webhook_template"
              })
          String type,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 128) String name,
      @Schema(
              description =
                  "The webhook, Slack, Teams or templated webhook URL (https; validated, SEC-51),"
                      + " or the e-mail recipients separated by commas; not used by telegram and"
                      + " snmp_trap")
          @Sensitive
          @Nullable String target,
      @Schema(
              description =
                  "Webhook: a signing secret of 32 to 256 printable characters, generated (and"
                      + " returned once) when absent. Telegram: the bot token")
          @Sensitive
          @Nullable String secret,
      @Schema(
              description =
                  "Allow a plain http URL (Telegram: API address); needs"
                      + " argos.alert.webhook.allow-http=true on the server")
          @JsonProperty("allow_http")
          @Nullable Boolean allowHttp,
      @Schema(description = "Telegram: a numeric chat id or @channel (at most 64 characters)")
          @JsonProperty("chat_id")
          @Nullable String chatId,
      @Schema(description = "Telegram: Bot API server (default https://api.telegram.org)")
          @JsonProperty("api_base")
          @Nullable String apiBase,
      @Schema(description = "Telegram: send warnings without a notification sound (default true)")
          @JsonProperty("silent_warn")
          @Nullable Boolean silentWarn,
      @Schema(description = "SNMP trap: receiver host name or IP address") @Nullable String host,
      @Schema(description = "SNMP trap: UDP port (default 162)", minimum = "1", maximum = "65535")
          @Nullable Integer port,
      @Schema(allowableValues = {"v2c", "v3"}) @Nullable String version,
      @Schema(
              allowableValues = {"trap", "inform"},
              description = "SNMP trap: default trap")
          @Nullable String pdu,
      @Schema(description = "SNMPv2c community (sent in clear text)") @Sensitive
          @Nullable String community,
      @Schema(description = "SNMPv3 user") @Nullable String user,
      @JsonProperty("security_level")
          @Schema(
              allowableValues = {"authPriv", "authNoPriv"},
              description = "SNMPv3: default authPriv; noAuthNoPriv is refused")
          @Nullable String securityLevel,
      @JsonProperty("auth_protocol")
          @Schema(
              allowableValues = {"sha1", "sha224", "sha256", "sha384", "sha512"},
              description = "SNMPv3: default sha256; md5 is refused, sha1 warned")
          @Nullable String authProtocol,
      @JsonProperty("auth_passphrase")
          @Schema(description = "SNMPv3: at least 8 characters")
          @Sensitive
          @Nullable String authPassphrase,
      @JsonProperty("priv_protocol")
          @Schema(
              allowableValues = {
                "aes128",
                "aes192-blumenthal",
                "aes256-blumenthal",
                "aes192-cisco",
                "aes256-cisco"
              },
              description = "SNMPv3: default aes128; des is refused")
          @Nullable String privProtocol,
      @JsonProperty("priv_passphrase")
          @Schema(description = "SNMPv3: at least 8 characters")
          @Sensitive
          @Nullable String privPassphrase,
      @JsonProperty("context_name") @Nullable String contextName,
      @JsonProperty("base_oid")
          @Schema(description = "SNMP trap: enterprise OID (default 1.3.6.1.4.1.32473.1)")
          @Nullable String baseOid,
      @Schema(
              allowableValues = {"POST", "PUT"},
              description = "Templated webhook: default POST")
          @Nullable String method,
      @JsonProperty("content_type") @Schema(allowableValues = {"json", "form", "text"})
          @Nullable String contentType,
      @Schema(description = "Templated webhook: at most 10 headers")
          @Nullable List<ChannelHeaderRequest> headers,
      @JsonProperty("body_template")
          @Schema(description = "Templated webhook: {{name}} and {{name|N}} only, at most 8 KiB")
          @Nullable String bodyTemplate,
      @JsonProperty("per_item") @Nullable Boolean perItem,
      @JsonProperty("success_match")
          @Schema(
              description = "Templated webhook: a literal the response must contain",
              maxLength = 128)
          @Nullable String successMatch,
      @Schema(description = "Templated webhook: add X-Argos-Signature") @Nullable Boolean sign) {

    @Override
    public String toString() {
      return "CreateChannelRequest[type=" + type + ", name=" + name + "]";
    }

    ChannelInput input() {
      return new ChannelInput(
          target,
          secret,
          allowHttp,
          chatId,
          apiBase,
          silentWarn,
          host,
          port,
          version,
          pdu,
          community,
          user,
          securityLevel,
          authProtocol,
          authPassphrase,
          privProtocol,
          privPassphrase,
          contextName,
          baseOid,
          method,
          contentType,
          headers == null ? null : headers.stream().map(ChannelHeaderRequest::input).toList(),
          bodyTemplate,
          perItem,
          successMatch,
          sign);
    }
  }

  /**
   * {@code PUT /alerts/channels/{id}}: only the re-entered fields; a field that is absent keeps its
   * value. Secrets (URL, bot token, community, passphrases) are re-entered or kept.
   */
  record UpdateChannelRequest(
      @Schema(maxLength = 128) @Nullable String name,
      @Schema(description = "A new URL or recipient list (re-entered in full)") @Sensitive
          @Nullable String target,
      @JsonProperty("allow_http") @Nullable Boolean allowHttp,
      @Nullable Boolean enabled,
      @Schema(description = "Telegram: a new bot token") @Sensitive @Nullable String secret,
      @JsonProperty("chat_id") @Nullable String chatId,
      @JsonProperty("api_base") @Nullable String apiBase,
      @JsonProperty("silent_warn") @Nullable Boolean silentWarn,
      @Nullable String host,
      @Nullable Integer port,
      @Nullable String version,
      @Nullable String pdu,
      @Sensitive @Nullable String community,
      @Nullable String user,
      @JsonProperty("security_level") @Nullable String securityLevel,
      @JsonProperty("auth_protocol") @Nullable String authProtocol,
      @JsonProperty("auth_passphrase") @Sensitive @Nullable String authPassphrase,
      @JsonProperty("priv_protocol") @Nullable String privProtocol,
      @JsonProperty("priv_passphrase") @Sensitive @Nullable String privPassphrase,
      @JsonProperty("context_name") @Nullable String contextName,
      @JsonProperty("base_oid") @Nullable String baseOid,
      @Nullable String method,
      @JsonProperty("content_type") @Nullable String contentType,
      @Schema(description = "The whole header list") @Nullable List<ChannelHeaderRequest> headers,
      @JsonProperty("body_template") @Nullable String bodyTemplate,
      @JsonProperty("per_item") @Nullable Boolean perItem,
      @JsonProperty("success_match") @Nullable String successMatch,
      @Nullable Boolean sign) {

    @Override
    public String toString() {
      return "UpdateChannelRequest[name=" + name + ", enabled=" + enabled + "]";
    }

    ChannelInput input() {
      return new ChannelInput(
          target,
          secret,
          allowHttp,
          chatId,
          apiBase,
          silentWarn,
          host,
          port,
          version,
          pdu,
          community,
          user,
          securityLevel,
          authProtocol,
          authPassphrase,
          privProtocol,
          privPassphrase,
          contextName,
          baseOid,
          method,
          contentType,
          headers == null ? null : headers.stream().map(ChannelHeaderRequest::input).toList(),
          bodyTemplate,
          perItem,
          successMatch,
          sign);
    }
  }

  /** {@code POST /alerts/channels/template-preview} (C-318). */
  record TemplatePreviewRequest(
      @JsonProperty("content_type")
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"json", "form", "text"})
          String contentType,
      @JsonProperty("body_template") @Schema(requiredMode = RequiredMode.REQUIRED)
          String bodyTemplate,
      @JsonProperty("per_item") @Nullable Boolean perItem) {}

  /** The rendered sample body: never sent. */
  record TemplatePreviewView(
      @Schema(description = "The body rendered with the fixed sample values (show as text)")
          @ArgosUntrusted
          String rendered,
      @JsonProperty("content_type") @Schema(allowableValues = {"json", "form", "text"})
          String contentType,
      @Schema(description = "UTF-8 bytes of the rendered body (at most 16 KiB)") int bytes) {}

  /** The created channel and its generated signing secret, shown once. */
  record CreatedChannelView(
      ChannelView channel,
      @Schema(
              description =
                  "Webhook (and templated webhook with sign): the generated signing secret, shown"
                      + " once (null when the request gave one, and for other types)")
          @JsonProperty("signing_key")
          @Sensitive
          @Nullable String signingKey) {

    @Override
    public String toString() {
      return "CreatedChannelView[" + channel.channelId() + "]";
    }
  }

  /** {@code POST /alerts/channels/{id}/test}: never the response body of the destination. */
  record TestResultView(
      boolean delivered,
      @Schema(description = "HTTP status, or the SMTP reply code; null without an answer")
          @JsonProperty("status_code")
          @Nullable Integer statusCode,
      @JsonProperty("duration_ms") long durationMs,
      @Schema(description = "Error code of a failed send (e.g. timeout, tls_failed, redirect)")
          @Nullable String error) {}

  /** {@code POST /alerts/channels/{id}/signing-key/rotate}: the new secret, shown once. */
  record RotatedKeyView(
      @JsonProperty("signing_key") @Sensitive String signingKey,
      @Schema(description = "The previous key signs too (a second v1= value) until this time")
          @JsonProperty("previous_valid_until")
          Instant previousValidUntil) {

    @Override
    public String toString() {
      return "RotatedKeyView[previousValidUntil=" + previousValidUntil + "]";
    }
  }
}
