/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validation of the settings of the channel types of ADR-0011 C-315~C-318 (12 §5.14.2, 14 §4.13, 16
 * §8.6~8.8) at create and change: the destination through {@link DestinationValidator} (422 {@code
 * webhook_destination_blocked}), every other field with a 422 {@code invalid_request} detail
 * ({@link ErrorCode#CHANNEL_SETTING_INVALID}), a missing required field with 400 {@code required}.
 * A change keeps every field it does not give ({@code current}), except the secrets bound to the
 * destination (ADR-0011 C-339 (4), 16 §8.6): when a change moves the channel to another destination
 * (Telegram {@code api_base}, the templated webhook URL, the SNMP receiver host or port) the stored
 * secret is dropped and the request must carry it again, else 422 {@code secret_required}, so a
 * stolen administrator session cannot send a stored secret to a server of its own.
 *
 * <p>Detail codes: {@code target: variable_not_allowed}, {@code secret:
 * required|invalid|secret_required}, {@code chat_id: invalid}, {@code api_base: invalid}, {@code
 * allow_http: not_supported}, {@code port: invalid}, {@code version: invalid}, {@code pdu:
 * invalid}, {@code community: invalid}, {@code user: invalid}, {@code security_level:
 * not_allowed|invalid}, {@code auth_protocol: not_allowed|invalid}, {@code auth_passphrase:
 * too_short|invalid}, {@code priv_protocol: not_allowed|invalid}, {@code priv_passphrase:
 * too_short|invalid}, {@code context_name: invalid}, {@code
 * community|auth_passphrase|priv_passphrase: secret_required}, {@code base_oid: invalid}, {@code
 * method: invalid}, {@code content_type: invalid}, {@code headers:
 * too_many|invalid_name:<name>|forbidden_name:<name>|duplicate:<name>|
 * value_too_long:<name>|invalid_value:<name>|variable_not_allowed:<name>|value_required:<name>|
 * secret_required:<name>}, {@code body_template:
 * required|too_long|invalid_syntax|unknown_variable:<name>|invalid_json|variable_outside_string|
 * invalid_form|rendered_too_long}, {@code success_match: invalid}.
 *
 * <p>Save warnings (14 §4.13 {@code warnings}, 16 §8.7): {@code snmp_v2c} (the community travels in
 * clear text), {@code snmp_sha1}, {@code snmp_auth_no_priv}.
 */
final class ChannelSettings {

  /** A validated configuration and its save warnings. */
  record Parsed(ChannelConfig config, List<String> warnings) {

    @Override
    public String toString() {
      return "Parsed[" + config + ", warnings=" + warnings + "]";
    }
  }

  /** Headers of a templated webhook at most. */
  static final int MAX_HEADERS = 10;

  /** Longest header value, bytes. */
  static final int MAX_HEADER_VALUE = 1024;

  /** Longest success literal. */
  static final int MAX_SUCCESS_MATCH = 128;

  /** Shortest SNMPv3 passphrase (RFC 3414 needs 8). */
  static final int MIN_PASSPHRASE = 8;

  /** Longest SNMPv3 passphrase or community. */
  static final int MAX_SECRET = 255;

  private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9-]{1,64}");
  private static final Pattern CHAT_ID =
      Pattern.compile("-?[0-9]{1,20}|@[A-Za-z][A-Za-z0-9_]{3,62}");
  private static final Pattern SNMP_USER = Pattern.compile("[A-Za-z0-9._@-]{1,32}");
  private static final Pattern CONTEXT = Pattern.compile("[A-Za-z0-9._-]{0,32}");

  /** Request headers the operator may not set: framing, the target and the signature. */
  static final Set<String> FORBIDDEN_HEADERS =
      Set.of(
          "host",
          "content-length",
          "content-type",
          "transfer-encoding",
          "connection",
          "keep-alive",
          "te",
          "trailer",
          "upgrade",
          "expect",
          "proxy-authorization",
          "proxy-connection",
          "x-argos-signature");

  /** The detail reason of a destination change without the secret (ADR-0011 C-339 (4)). */
  static final String SECRET_REQUIRED = "secret_required";

  private final DestinationValidator validator;

  ChannelSettings(DestinationValidator validator) {
    this.validator = Objects.requireNonNull(validator, "validator");
  }

  /** Teams: an https URL only. */
  Parsed teams(ChannelInput in, ChannelConfig current) {
    if (Boolean.TRUE.equals(in.allowHttp())) {
      throw invalid("allow_http", "not_supported");
    }
    String url = in.target() != null ? url(in.target(), false) : requireCurrent(current).url();
    if (in.target() == null) {
      validator.validate(url, false);
    }
    return new Parsed(ChannelConfig.url(url, false), List.of());
  }

  /** Telegram: bot token, chat id, API address, silent warnings. */
  Parsed telegram(ChannelInput in, ChannelConfig current) {
    ChannelConfig.Telegram old = current == null ? null : current.telegram();
    String token = null;
    if (in.secret() != null) {
      token = in.secret().strip();
      if (!TelegramChannel.TOKEN.matcher(token).matches()) {
        throw invalid("secret", "invalid");
      }
    } else if (old == null) {
      throw required("secret");
    }
    String chatId = in.chatId() != null ? in.chatId().strip() : old == null ? null : old.chatId();
    if (chatId == null || chatId.isEmpty()) {
      throw required("chat_id");
    }
    if (chatId.length() > 64 || !CHAT_ID.matcher(chatId).matches()) {
      throw invalid("chat_id", "invalid");
    }
    boolean allowHttp =
        in.allowHttp() != null ? in.allowHttp() : current != null && current.allowHttp();
    String apiBase =
        in.apiBase() != null
            ? in.apiBase().strip()
            : old == null ? ChannelConfig.Telegram.DEFAULT_API_BASE : old.apiBase();
    if (apiBase.isEmpty()) {
      apiBase = ChannelConfig.Telegram.DEFAULT_API_BASE;
    }
    while (apiBase.endsWith("/")) {
      apiBase = apiBase.substring(0, apiBase.length() - 1);
    }
    if (apiBase.contains("{{") || apiBase.contains("?") || apiBase.contains("#")) {
      throw invalid("api_base", "invalid");
    }
    try {
      validator.validate(apiBase, allowHttp);
    } catch (DestinationBlockedException e) {
      throw e.about("api_base");
    }
    if (token == null) {
      // C-339 (4): the bot token travels in the request path, so it only goes on to the API
      // address it was entered for.
      if (!sameDestination(apiBase, old.apiBase())) {
        throw invalid("secret", SECRET_REQUIRED);
      }
      token = old.botToken();
    }
    boolean silent = in.silentWarn() != null ? in.silentWarn() : old == null || old.silentWarn();
    return new Parsed(
        ChannelConfig.telegram(
            new ChannelConfig.Telegram(token, chatId, apiBase, silent), allowHttp),
        List.of());
  }

  /** SNMP trap: receiver, version, PDU, credentials, base OID (16 §8.7 defaults and refusals). */
  Parsed snmp(ChannelInput in, ChannelConfig current) {
    if (Boolean.TRUE.equals(in.allowHttp())) {
      throw invalid("allow_http", "not_supported");
    }
    ChannelConfig.Snmp old = current == null ? null : current.snmp();
    String host = in.host() != null ? in.host().strip() : old == null ? null : old.host();
    if (host == null || host.isEmpty()) {
      throw required("host");
    }
    int port = in.port() != null ? in.port() : old == null ? 162 : old.port();
    if (port < 1 || port > 65535) {
      throw invalid("port", "invalid");
    }
    try {
      host = validator.validateUdp(host, port).host();
    } catch (DestinationBlockedException e) {
      throw e.about("host");
    }
    String version =
        lower(in.version() != null ? in.version() : old == null ? null : old.version());
    if (version == null) {
      throw required("version");
    }
    if (!version.equals("v2c") && !version.equals("v3")) {
      throw invalid("version", "invalid");
    }
    String pdu = lower(in.pdu() != null ? in.pdu() : old == null ? "trap" : old.pdu());
    if (!pdu.equals("trap") && !pdu.equals("inform")) {
      throw invalid("pdu", "invalid");
    }
    String baseOid =
        in.baseOid() != null
            ? in.baseOid().strip()
            : old == null ? SnmpTrapOids.DEFAULT_BASE_OID : old.baseOid();
    if (baseOid.isEmpty()) {
      baseOid = SnmpTrapOids.DEFAULT_BASE_OID;
    }
    if (!SnmpTrapOids.validBase(baseOid)) {
      throw invalid("base_oid", "invalid");
    }
    boolean sameVersion = old != null && old.version().equals(version);
    // C-339 (4): the community and the passphrases stay only while the receiver stays.
    boolean moved = old != null && (!host.equalsIgnoreCase(old.host()) || port != old.port());
    List<String> warnings = new ArrayList<>();
    if (version.equals("v2c")) {
      if (moved && sameVersion && in.community() == null) {
        throw invalid("community", SECRET_REQUIRED);
      }
      String community =
          in.community() != null ? in.community() : sameVersion ? old.community() : null;
      if (community == null || community.isEmpty()) {
        throw required("community");
      }
      if (community.length() > MAX_SECRET || !printable(community)) {
        throw invalid("community", "invalid");
      }
      warnings.add("snmp_v2c");
      return new Parsed(
          ChannelConfig.snmp(
              new ChannelConfig.Snmp(
                  host, port, version, pdu, community, null, null, null, null, null, null, null,
                  baseOid)),
          warnings);
    }
    String user = in.user() != null ? in.user().strip() : sameVersion ? old.user() : null;
    if (user == null || user.isEmpty()) {
      throw required("user");
    }
    if (!SNMP_USER.matcher(user).matches()) {
      throw invalid("user", "invalid");
    }
    String level =
        securityLevel(
            in.securityLevel() != null
                ? in.securityLevel()
                : sameVersion && old.securityLevel() != null ? old.securityLevel() : "authPriv");
    String authKey =
        in.authProtocol() != null
            ? in.authProtocol()
            : sameVersion && old.authProtocol() != null
                ? old.authProtocol()
                : AuthProtocol.DEFAULT.key();
    AuthProtocol auth;
    try {
      auth = AuthProtocol.of(authKey);
    } catch (IllegalArgumentException e) {
      throw invalid("auth_protocol", "invalid");
    }
    if (auth == AuthProtocol.MD5) {
      throw invalid("auth_protocol", "not_allowed");
    }
    if (auth == AuthProtocol.SHA1) {
      warnings.add("snmp_sha1");
    }
    if (moved && sameVersion && in.authPassphrase() == null) {
      throw invalid("auth_passphrase", SECRET_REQUIRED);
    }
    String authPass =
        in.authPassphrase() != null
            ? in.authPassphrase()
            : sameVersion ? old.authPassphrase() : null;
    passphrase("auth_passphrase", authPass);
    String privKey = null;
    String privPass = null;
    if (level.equals("authPriv")) {
      String privIn =
          in.privProtocol() != null
              ? in.privProtocol()
              : sameVersion && old.privProtocol() != null ? old.privProtocol() : "aes128";
      PrivProtocol priv;
      try {
        priv = PrivProtocol.of(privIn);
      } catch (IllegalArgumentException e) {
        throw invalid("priv_protocol", "invalid");
      }
      if (priv == PrivProtocol.DES) {
        throw invalid("priv_protocol", "not_allowed");
      }
      privKey = priv.key();
      if (moved && sameVersion && in.privPassphrase() == null && old.privPassphrase() != null) {
        throw invalid("priv_passphrase", SECRET_REQUIRED);
      }
      privPass =
          in.privPassphrase() != null
              ? in.privPassphrase()
              : sameVersion ? old.privPassphrase() : null;
      passphrase("priv_passphrase", privPass);
    } else {
      warnings.add("snmp_auth_no_priv");
    }
    String context =
        in.contextName() != null
            ? in.contextName().strip()
            : sameVersion ? old.contextName() : null;
    if (context != null && !CONTEXT.matcher(context).matches()) {
      throw invalid("context_name", "invalid");
    }
    if (context != null && context.isEmpty()) {
      context = null;
    }
    return new Parsed(
        ChannelConfig.snmp(
            new ChannelConfig.Snmp(
                host,
                port,
                version,
                pdu,
                null,
                user,
                level,
                auth.key(),
                authPass,
                privKey,
                privPass,
                context,
                baseOid)),
        warnings);
  }

  /** The templated webhook: URL, method, format, headers, template, success literal, signing. */
  Parsed template(ChannelInput in, ChannelConfig current) {
    ChannelConfig.Template old = current == null ? null : current.template();
    boolean allowHttp =
        in.allowHttp() != null ? in.allowHttp() : current != null && current.allowHttp();
    String url;
    if (in.target() != null) {
      url = url(in.target(), allowHttp);
    } else {
      url = requireCurrent(current).url();
      validator.validate(url, allowHttp);
    }
    String method =
        (in.method() != null ? in.method() : old == null ? "POST" : old.method())
            .strip()
            .toUpperCase(Locale.ROOT);
    if (!method.equals("POST") && !method.equals("PUT")) {
      throw invalid("method", "invalid");
    }
    String contentType =
        in.contentType() != null ? in.contentType() : old == null ? null : old.contentType();
    if (contentType == null) {
      throw required("content_type");
    }
    BodyTemplate.Format format =
        BodyTemplate.Format.of(contentType).orElseThrow(() -> invalid("content_type", "invalid"));
    // C-339 (4): stored secret header values go only to the URL they were entered for.
    boolean moved = old != null && current.url() != null && !sameDestination(url, current.url());
    List<ChannelConfig.Header> headers = headers(in.headers(), old, moved);
    String body =
        in.bodyTemplate() != null ? in.bodyTemplate() : old == null ? null : old.bodyTemplate();
    checkTemplate(body, format);
    boolean perItem = in.perItem() != null ? in.perItem() : old != null && old.perItem();
    String successMatch =
        in.successMatch() != null ? in.successMatch() : old == null ? null : old.successMatch();
    if (successMatch != null && successMatch.isEmpty()) {
      successMatch = null;
    }
    if (successMatch != null
        && (successMatch.length() > MAX_SUCCESS_MATCH
            || successMatch.chars().anyMatch(Character::isISOControl))) {
      throw invalid("success_match", "invalid");
    }
    boolean sign = in.sign() != null ? in.sign() : old != null && old.sign();
    return new Parsed(
        ChannelConfig.template(
            url,
            allowHttp,
            new ChannelConfig.Template(
                method, format.wire(), headers, body, perItem, successMatch, sign)),
        List.of());
  }

  /**
   * The save check of a body template (16 §8.8), also the check of {@code template-preview}.
   *
   * @return the parsed template
   */
  static BodyTemplate checkTemplate(String body, BodyTemplate.Format format) {
    if (body == null || body.isEmpty()) {
      throw required("body_template");
    }
    try {
      BodyTemplate template = BodyTemplate.parse(body, format);
      template.check();
      return template;
    } catch (BodyTemplate.InvalidTemplateException e) {
      if ("required".equals(e.reason())) {
        throw required("body_template");
      }
      throw invalid("body_template", e.reason());
    }
  }

  private static List<ChannelConfig.Header> headers(
      List<ChannelInput.HeaderInput> given, ChannelConfig.Template old, boolean moved) {
    if (given == null) {
      if (old == null) {
        return List.of();
      }
      if (moved) {
        for (ChannelConfig.Header o : old.headers()) {
          if (o.secret()) {
            throw invalid("headers", SECRET_REQUIRED + ":" + o.name());
          }
        }
      }
      return old.headers();
    }
    if (given.size() > MAX_HEADERS) {
      throw invalid("headers", "too_many");
    }
    List<ChannelConfig.Header> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (ChannelInput.HeaderInput h : given) {
      String name = h == null || h.name() == null ? "" : h.name().strip();
      if (!HEADER_NAME.matcher(name).matches()) {
        throw invalid("headers", "invalid_name:" + safeName(name));
      }
      String lower = name.toLowerCase(Locale.ROOT);
      if (FORBIDDEN_HEADERS.contains(lower) || lower.startsWith("proxy-")) {
        throw invalid("headers", "forbidden_name:" + name);
      }
      if (!seen.add(lower)) {
        throw invalid("headers", "duplicate:" + name);
      }
      boolean secret = Boolean.TRUE.equals(h.secret());
      String value = h.value();
      if (value == null && secret && old != null) {
        for (ChannelConfig.Header o : old.headers()) {
          if (o.secret() && o.name().equalsIgnoreCase(name)) {
            if (moved) {
              throw invalid("headers", SECRET_REQUIRED + ":" + name);
            }
            value = o.value();
          }
        }
      }
      if (value == null) {
        throw invalid("headers", "value_required:" + name);
      }
      if (value.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_VALUE) {
        throw invalid("headers", "value_too_long:" + name);
      }
      if (value.contains("{{")) {
        throw invalid("headers", "variable_not_allowed:" + name);
      }
      if (!headerValue(value)) {
        throw invalid("headers", "invalid_value:" + name);
      }
      out.add(new ChannelConfig.Header(name, value, secret));
    }
    return out;
  }

  /** A URL target: no variables, then the destination validation (422 on refusal). */
  private String url(String target, boolean allowHttp) {
    String url = target.strip();
    if (url.isEmpty()) {
      throw required("target");
    }
    if (url.contains("{{") || url.contains("}}")) {
      throw invalid("target", "variable_not_allowed");
    }
    validator.validate(url, allowHttp);
    return url;
  }

  /**
   * Whether two URLs name the same destination (ADR-0011 C-339 (4)): the same scheme, host and port
   * (case of the scheme and host and an explicit default port ignored), the same path (a trailing
   * slash ignored) and the same query. Anything else, an unparsable URL included, is another
   * destination: a path or query can select another tenant of a shared host.
   */
  static boolean sameDestination(String a, String b) {
    if (a == null || b == null) {
      return false;
    }
    if (a.equals(b)) {
      return true;
    }
    try {
      URI x = new URI(a.strip());
      URI y = new URI(b.strip());
      String sx = lower(x.getScheme());
      String sy = lower(y.getScheme());
      if (sx == null || !sx.equals(sy) || x.getHost() == null || y.getHost() == null) {
        return false;
      }
      return x.getHost().equalsIgnoreCase(y.getHost())
          && port(sx, x.getPort()) == port(sy, y.getPort())
          && path(x.getRawPath()).equals(path(y.getRawPath()))
          && Objects.equals(x.getRawQuery(), y.getRawQuery())
          && Objects.equals(x.getRawUserInfo(), y.getRawUserInfo());
    } catch (URISyntaxException e) {
      return false;
    }
  }

  private static int port(String scheme, int port) {
    if (port >= 0) {
      return port;
    }
    return "http".equals(scheme) ? 80 : "https".equals(scheme) ? 443 : -1;
  }

  private static String path(String raw) {
    String p = raw == null ? "" : raw;
    while (p.endsWith("/")) {
      p = p.substring(0, p.length() - 1);
    }
    return p;
  }

  private static ChannelConfig requireCurrent(ChannelConfig current) {
    if (current == null || current.url() == null) {
      throw required("target");
    }
    return current;
  }

  private static void passphrase(String field, String value) {
    if (value == null || value.isEmpty()) {
      throw required(field);
    }
    if (value.length() < MIN_PASSPHRASE) {
      throw invalid(field, "too_short");
    }
    if (value.length() > MAX_SECRET || !printable(value)) {
      throw invalid(field, "invalid");
    }
  }

  private static String securityLevel(String value) {
    String v = value.strip();
    if (v.equalsIgnoreCase("authPriv")) {
      return "authPriv";
    }
    if (v.equalsIgnoreCase("authNoPriv")) {
      return "authNoPriv";
    }
    if (v.equalsIgnoreCase("noAuthNoPriv")) {
      throw invalid("security_level", "not_allowed");
    }
    throw invalid("security_level", "invalid");
  }

  private static boolean printable(String s) {
    return s.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
  }

  /** A header value of printable ASCII (the client refuses anything else). */
  private static boolean headerValue(String s) {
    return printable(s);
  }

  private static String safeName(String name) {
    String n = name.length() > 64 ? name.substring(0, 64) : name;
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < n.length(); i++) {
      char c = n.charAt(i);
      sb.append(c >= 0x20 && c < 0x7f ? c : '?');
    }
    return sb.toString();
  }

  private static String lower(String s) {
    return s == null ? null : s.strip().toLowerCase(Locale.ROOT);
  }

  static ApiException invalid(String field, String reason) {
    return new ApiException(ErrorCode.CHANNEL_SETTING_INVALID).detail(field, reason);
  }

  static ApiException required(String field) {
    return new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "required");
  }
}
