/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The configuration of a channel, as it is encrypted into {@code config_enc} (SEC-52, SEC-125): the
 * URL of a webhook, Slack, Teams or templated webhook channel with its {@code allow_http} flag, the
 * recipients of an e-mail channel, and the settings of the types of ADR-0011 C-315 ({@link
 * Telegram}, {@link Snmp}, {@link Template}). Decrypted only for a delivery, a test send or a
 * change. {@link #toString()} shows the masked form only.
 *
 * <p>The masked copy ({@link #maskedJson}, column {@code config_masked}) holds the masked target,
 * the settings that are not secret (14 §4.13 {@code settings}) and the save warnings; never a URL
 * path, token, community, passphrase or secret header value (16 §8.6).
 *
 * @param url the destination URL (webhook, Slack, Teams, templated webhook), or null
 * @param allowHttp whether the channel accepts an {@code http} URL (with {@code
 *     argos.alert.webhook.allow-http}); for Telegram it applies to {@code api_base}
 * @param recipients the recipients (e-mail), empty otherwise
 * @param telegram the Telegram settings, or null
 * @param snmp the SNMP trap settings, or null
 * @param template the templated webhook settings, or null
 */
public record ChannelConfig(
    String url,
    boolean allowHttp,
    List<String> recipients,
    Telegram telegram,
    Snmp snmp,
    Template template) {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  public ChannelConfig {
    recipients = recipients == null ? List.of() : List.copyOf(recipients);
  }

  /** A configuration of the three WO-25 types. */
  public ChannelConfig(String url, boolean allowHttp, List<String> recipients) {
    this(url, allowHttp, recipients, null, null, null);
  }

  /** A URL configuration (webhook, Slack, Teams). */
  public static ChannelConfig url(String url, boolean allowHttp) {
    return new ChannelConfig(url, allowHttp, List.of());
  }

  /** An e-mail configuration. */
  public static ChannelConfig recipients(List<String> recipients) {
    return new ChannelConfig(null, false, recipients);
  }

  /** A Telegram configuration ({@code allowHttp} applies to the API address). */
  public static ChannelConfig telegram(Telegram telegram, boolean allowHttp) {
    return new ChannelConfig(null, allowHttp, List.of(), telegram, null, null);
  }

  /** An SNMP trap configuration. */
  public static ChannelConfig snmp(Snmp snmp) {
    return new ChannelConfig(null, false, List.of(), null, snmp, null);
  }

  /** A templated webhook configuration. */
  public static ChannelConfig template(String url, boolean allowHttp, Template template) {
    return new ChannelConfig(url, allowHttp, List.of(), null, null, template);
  }

  /**
   * Telegram (12 §5.14.2). {@code botToken} is the secret; {@code apiBase} is a Bot API server
   * address (default {@link #DEFAULT_API_BASE}) validated like any destination URL.
   *
   * @param botToken the bot token (secret, part of the request path)
   * @param chatId a numeric chat id or {@code @channel}
   * @param apiBase the Bot API server, without a trailing slash
   * @param silentWarn send warnings with {@code disable_notification}
   */
  public record Telegram(String botToken, String chatId, String apiBase, boolean silentWarn) {

    /** The official Bot API server. */
    public static final String DEFAULT_API_BASE = "https://api.telegram.org";

    public Telegram {
      Objects.requireNonNull(botToken, "botToken");
      Objects.requireNonNull(chatId, "chatId");
      apiBase = apiBase == null ? DEFAULT_API_BASE : apiBase;
    }

    @Override
    public String toString() {
      return "Telegram[chatId=" + chatId + ", token=****]";
    }
  }

  /**
   * SNMP trap (12 §5.14.2, C-317). The community and the two passphrases are secrets.
   *
   * @param host the receiver host (name or IP literal)
   * @param port the UDP port
   * @param version {@code v2c} or {@code v3}
   * @param pdu {@code trap} or {@code inform}
   * @param community the v2c community (secret), or null for v3
   * @param user the v3 user, or null
   * @param securityLevel {@code authPriv} or {@code authNoPriv} (v3), or null
   * @param authProtocol the authentication protocol key ({@code sha256}, ...) (v3), or null
   * @param authPassphrase the authentication passphrase (secret) (v3), or null
   * @param privProtocol the privacy protocol key ({@code aes128}, ...) (v3 authPriv), or null
   * @param privPassphrase the privacy passphrase (secret) (v3 authPriv), or null
   * @param contextName the v3 context name, or null
   * @param baseOid the enterprise OID under which the notifications are defined
   */
  public record Snmp(
      String host,
      int port,
      String version,
      String pdu,
      String community,
      String user,
      String securityLevel,
      String authProtocol,
      String authPassphrase,
      String privProtocol,
      String privPassphrase,
      String contextName,
      String baseOid) {

    public Snmp {
      Objects.requireNonNull(host, "host");
      Objects.requireNonNull(version, "version");
      Objects.requireNonNull(pdu, "pdu");
      Objects.requireNonNull(baseOid, "baseOid");
    }

    /** Whether this is SNMPv3. */
    public boolean v3() {
      return "v3".equals(version);
    }

    /** Whether the receiver must acknowledge (InformRequest). */
    public boolean inform() {
      return "inform".equals(pdu);
    }

    @Override
    public String toString() {
      return "Snmp[" + host + ":" + port + ", " + version + ", " + pdu + ", secrets=****]";
    }
  }

  /**
   * One request header of a templated webhook (12 §5.14.2): a header marked secret keeps its value
   * in {@code config_enc} only and is shown as {@code ****}.
   *
   * @param name the header name ({@code [A-Za-z0-9-]{1,64}})
   * @param value the value (at most 1 KiB, printable ASCII, no template variables)
   * @param secret whether the value is a secret
   */
  public record Header(String name, String value, boolean secret) {

    public Header {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(value, "value");
    }

    @Override
    public String toString() {
      return "Header[" + name + (secret ? ", ****]" : "]");
    }
  }

  /**
   * A templated webhook (12 §5.14.2, 16 §8.8, C-318).
   *
   * @param method {@code POST} or {@code PUT}
   * @param contentType {@code json}, {@code form} or {@code text}
   * @param headers at most 10 extra headers
   * @param bodyTemplate the body template (at most 8 KiB)
   * @param perItem one request per item (at most 20) instead of one per notification
   * @param successMatch a literal the response body must contain, or null
   * @param sign add {@code X-Argos-Signature} with the channel's signing keys
   */
  public record Template(
      String method,
      String contentType,
      List<Header> headers,
      String bodyTemplate,
      boolean perItem,
      String successMatch,
      boolean sign) {

    public Template {
      Objects.requireNonNull(method, "method");
      Objects.requireNonNull(contentType, "contentType");
      headers = headers == null ? List.of() : List.copyOf(headers);
      Objects.requireNonNull(bodyTemplate, "bodyTemplate");
    }

    @Override
    public String toString() {
      return "Template[" + method + ", " + contentType + ", headers=" + headers.size() + "]";
    }
  }

  /** The JSON that is encrypted. */
  public String toJson() {
    ObjectNode node = JSON.createObjectNode();
    if (url != null) {
      node.put("url", url);
      node.put("allow_http", allowHttp);
    }
    if (!recipients.isEmpty()) {
      ArrayNode array = node.putArray("recipients");
      recipients.forEach(array::add);
    }
    if (telegram != null) {
      node.put("allow_http", allowHttp);
      ObjectNode t = node.putObject("telegram");
      t.put("bot_token", telegram.botToken());
      t.put("chat_id", telegram.chatId());
      t.put("api_base", telegram.apiBase());
      t.put("silent_warn", telegram.silentWarn());
    }
    if (snmp != null) {
      ObjectNode s = node.putObject("snmp");
      s.put("host", snmp.host());
      s.put("port", snmp.port());
      s.put("version", snmp.version());
      s.put("pdu", snmp.pdu());
      putIfPresent(s, "community", snmp.community());
      putIfPresent(s, "user", snmp.user());
      putIfPresent(s, "security_level", snmp.securityLevel());
      putIfPresent(s, "auth_protocol", snmp.authProtocol());
      putIfPresent(s, "auth_passphrase", snmp.authPassphrase());
      putIfPresent(s, "priv_protocol", snmp.privProtocol());
      putIfPresent(s, "priv_passphrase", snmp.privPassphrase());
      putIfPresent(s, "context_name", snmp.contextName());
      s.put("base_oid", snmp.baseOid());
    }
    if (template != null) {
      ObjectNode t = node.putObject("template");
      t.put("method", template.method());
      t.put("content_type", template.contentType());
      ArrayNode headers = t.putArray("headers");
      for (Header h : template.headers()) {
        ObjectNode o = headers.addObject();
        o.put("name", h.name());
        o.put("value", h.value());
        o.put("secret", h.secret());
      }
      t.put("body_template", template.bodyTemplate());
      t.put("per_item", template.perItem());
      putIfPresent(t, "success_match", template.successMatch());
      t.put("sign", template.sign());
    }
    return JSON.writeValueAsString(node);
  }

  /** The configuration of a decrypted JSON (rows of every version). */
  public static ChannelConfig fromJson(String json) {
    JsonNode node = JSON.readTree(json);
    String url = text(node, "url");
    boolean allowHttp = node.path("allow_http").asBoolean(false);
    List<String> recipients = new ArrayList<>();
    for (JsonNode r : node.path("recipients")) {
      recipients.add(r.asString());
    }
    Telegram telegram = null;
    JsonNode t = node.path("telegram");
    if (t.isObject()) {
      telegram =
          new Telegram(
              text(t, "bot_token"),
              text(t, "chat_id"),
              text(t, "api_base"),
              t.path("silent_warn").asBoolean(true));
    }
    Snmp snmp = null;
    JsonNode s = node.path("snmp");
    if (s.isObject()) {
      snmp =
          new Snmp(
              text(s, "host"),
              s.path("port").asInt(162),
              text(s, "version"),
              text(s, "pdu"),
              text(s, "community"),
              text(s, "user"),
              text(s, "security_level"),
              text(s, "auth_protocol"),
              text(s, "auth_passphrase"),
              text(s, "priv_protocol"),
              text(s, "priv_passphrase"),
              text(s, "context_name"),
              text(s, "base_oid"));
    }
    Template template = null;
    JsonNode tp = node.path("template");
    if (tp.isObject()) {
      List<Header> headers = new ArrayList<>();
      for (JsonNode h : tp.path("headers")) {
        headers.add(
            new Header(text(h, "name"), text(h, "value"), h.path("secret").asBoolean(false)));
      }
      template =
          new Template(
              text(tp, "method"),
              text(tp, "content_type"),
              headers,
              text(tp, "body_template"),
              tp.path("per_item").asBoolean(false),
              text(tp, "success_match"),
              tp.path("sign").asBoolean(false));
    }
    return new ChannelConfig(url, allowHttp, recipients, telegram, snmp, template);
  }

  /** The masked target the API shows (SEC-52, SEC-125). */
  public String maskedTarget() {
    if (telegram != null) {
      return "****";
    }
    if (snmp != null) {
      String h = snmp.host().indexOf(':') >= 0 ? "[" + snmp.host() + "]" : snmp.host();
      return "udp://" + h + ":" + snmp.port();
    }
    return url != null ? ChannelMasking.maskUrl(url) : ChannelMasking.maskRecipients(recipients);
  }

  /**
   * The masked JSON of {@code config_masked}: the masked target, {@code allow_http} or the
   * recipient count, the settings that are not secret (14 §4.13) and the save warnings.
   */
  public String maskedJson(ChannelType type, List<String> warnings) {
    ObjectNode node = JSON.createObjectNode();
    node.put("target", maskedTarget());
    if (type == ChannelType.EMAIL) {
      node.put("recipients", recipients.size());
    } else if (type != ChannelType.SNMP_TRAP) {
      node.put("allow_http", allowHttp);
    }
    ObjectNode settings = settingsJson();
    if (settings != null) {
      node.set("settings", settings);
    }
    if (warnings != null && !warnings.isEmpty()) {
      ArrayNode array = node.putArray("warnings");
      warnings.forEach(array::add);
    }
    return JSON.writeValueAsString(node);
  }

  /** The masked JSON without warnings. */
  public String maskedJson(ChannelType type) {
    return maskedJson(type, List.of());
  }

  /** The settings that are not secret (14 §4.13 {@code settings}), or null for none. */
  private ObjectNode settingsJson() {
    if (telegram != null) {
      ObjectNode s = JSON.createObjectNode();
      s.put("chat_id", telegram.chatId());
      s.put("api_base_host", ChannelMasking.hostOf(telegram.apiBase()));
      s.put("silent_warn", telegram.silentWarn());
      return s;
    }
    if (snmp != null) {
      ObjectNode s = JSON.createObjectNode();
      s.put("host", snmp.host());
      s.put("port", snmp.port());
      s.put("version", snmp.version());
      s.put("pdu", snmp.pdu());
      putIfPresent(s, "security_level", snmp.securityLevel());
      putIfPresent(s, "auth_protocol", snmp.authProtocol());
      putIfPresent(s, "priv_protocol", snmp.privProtocol());
      putIfPresent(s, "user", snmp.user());
      putIfPresent(s, "context_name", snmp.contextName());
      s.put("base_oid", snmp.baseOid());
      return s;
    }
    if (template != null) {
      ObjectNode s = JSON.createObjectNode();
      s.put("method", template.method());
      s.put("content_type", template.contentType());
      s.put("per_item", template.perItem());
      ArrayNode names = s.putArray("header_names");
      ArrayNode secretNames = s.putArray("secret_header_names");
      for (Header h : template.headers()) {
        names.add(h.name());
        if (h.secret()) {
          secretNames.add(h.name());
        }
      }
      s.put("body_template", template.bodyTemplate());
      putIfPresent(s, "success_match", template.successMatch());
      s.put("sign", template.sign());
      return s;
    }
    return null;
  }

  /** The domains of the recipients, lower case. */
  public List<String> recipientDomains() {
    List<String> domains = new ArrayList<>();
    for (String r : recipients) {
      domains.add(r.substring(r.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT));
    }
    return domains;
  }

  private static void putIfPresent(ObjectNode node, String name, String value) {
    if (value != null) {
      node.put(name, value);
    }
  }

  private static String text(JsonNode node, String name) {
    JsonNode v = node.path(name);
    return v.isString() ? v.asString() : null;
  }

  @Override
  public String toString() {
    return "ChannelConfig[" + maskedTarget() + "]";
  }
}
