/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.config.ArgosProperties;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.alert.channel.SigningKeyRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Administration of the notification channels (14 §4.13 {@code /alerts/channels*}, 12 §5.5, 16 §8):
 * create, change, delete, test send and signing key rotation, each with its audit event (16 §11.1).
 * Secrets are encrypted before they reach the database ({@link ChannelVault}) and shown only in
 * masked form; a generated signing secret is returned once.
 *
 * <p>Without a master key every operation that stores or reads a secret answers 409 {@code
 * secret_unavailable} (WO-25 assumption, PM question 2).
 */
@Service
public class ChannelService {

  /** Channels at most (each enabled channel receives every self alert). */
  public static final int MAX_CHANNELS = 200;

  /** Longest channel name (V001 {@code name VARCHAR(128)}). */
  public static final int MAX_NAME = 128;

  /** Grace of the previous signing key after a rotation (16 §8.4). */
  public static final Duration ROTATION_GRACE = Duration.ofDays(7);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final ChannelRepository channels;
  private final ChannelVault vault;
  private final DestinationValidator validator;
  private final ChannelSenders senders;
  private final AuditService audit;
  private final Clock clock;
  private final String publicUrl;
  private final ChannelSettings settings;

  public ChannelService(
      ChannelRepository channels,
      ChannelVault vault,
      DestinationValidator validator,
      ChannelSenders senders,
      AuditService audit,
      Clock clock,
      ArgosProperties properties) {
    this.channels = channels;
    this.vault = vault;
    this.validator = validator;
    this.senders = senders;
    this.audit = audit;
    this.clock = clock;
    this.publicUrl = properties.web().publicUrl();
    this.settings = new ChannelSettings(validator);
  }

  /**
   * A channel as the API lists it: the target always masked (SEC-52).
   *
   * @param id channel id
   * @param type type
   * @param name name (operator text)
   * @param targetMasked masked URL or recipients
   * @param enabled whether deliveries go to it
   * @param status {@code ok} or {@code failing}
   * @param lastSuccessAt last successful delivery
   * @param lastFailureAt last failed delivery
   * @param consecutiveFailures failed deliveries since the last success
   * @param signingEnabled whether requests are signed (webhook with a valid key, templated webhook
   *     with {@code sign} and a valid key)
   * @param allowHttp whether the channel asked for plain http
   * @param createdAt creation
   * @param updatedAt last change
   * @param settings the settings that are not secret (14 §4.13, C-315), or null
   * @param warnings the save warnings ({@code snmp_v2c}, {@code snmp_sha1}, {@code
   *     snmp_auth_no_priv})
   */
  public record Summary(
      UUID id,
      ChannelType type,
      String name,
      String targetMasked,
      boolean enabled,
      String status,
      Instant lastSuccessAt,
      Instant lastFailureAt,
      int consecutiveFailures,
      boolean signingEnabled,
      boolean allowHttp,
      Instant createdAt,
      Instant updatedAt,
      JsonNode settings,
      List<String> warnings) {

    public Summary {
      warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
  }

  /**
   * {@code POST /alerts/channels}.
   *
   * @param type a {@link ChannelType} wire value
   * @param name channel name
   * @param input the type's fields: the URL (webhook, Slack, Teams, templated webhook) or the
   *     recipients (e-mail), a webhook signing secret of the caller's choice (null to generate one)
   *     or the Telegram bot token, {@code allow_http}, and the fields of C-315
   */
  public record CreateCommand(String type, String name, ChannelInput input) {

    public CreateCommand {
      input = input == null ? ChannelInput.basic(null, null, null) : input;
    }

    /** A webhook, Slack or e-mail channel (WO-25 fields). */
    public CreateCommand(
        String type, String name, String target, String secret, Boolean allowHttp) {
      this(type, name, ChannelInput.basic(target, secret, allowHttp));
    }

    /** The URL or recipients. */
    public String target() {
      return input.target();
    }

    /** The webhook signing secret or Telegram bot token. */
    public String secret() {
      return input.secret();
    }

    /** {@code allow_http}. */
    public Boolean allowHttp() {
      return input.allowHttp();
    }

    @Override
    public String toString() {
      return "CreateCommand[type=" + type + ", name=" + name + "]";
    }
  }

  /** A created channel and, when generated, its signing secret (shown once). */
  public record Created(Summary channel, String signingSecret) {

    @Override
    public String toString() {
      return "Created[" + channel.id() + "]";
    }
  }

  /** {@code PUT /alerts/channels/{id}}: only the re-entered fields; null keeps the value. */
  public record UpdateCommand(String name, Boolean enabled, ChannelInput input) {

    public UpdateCommand {
      input = input == null ? ChannelInput.basic(null, null, null) : input;
    }

    /** A change of the WO-25 fields. */
    public UpdateCommand(String name, String target, Boolean allowHttp, Boolean enabled) {
      this(name, enabled, ChannelInput.basic(target, null, allowHttp));
    }

    /** The re-entered URL or recipients. */
    public String target() {
      return input.target();
    }

    /** {@code allow_http}. */
    public Boolean allowHttp() {
      return input.allowHttp();
    }

    @Override
    public String toString() {
      return "UpdateCommand[name=" + name + ", enabled=" + enabled + "]";
    }
  }

  /**
   * {@code POST /alerts/channels/template-preview}: a body template rendered with the fixed sample
   * values, never sent.
   *
   * @param rendered the rendered body (the first request's with {@code per_item})
   * @param format {@code json}, {@code form} or {@code text}
   * @param bytes its UTF-8 length
   */
  public record Preview(String rendered, String format, int bytes) {}

  /** The outcome of a test send: never the response body. */
  public record TestResult(boolean delivered, Integer statusCode, long durationMs, String error) {}

  /** A rotated signing key: the new secret (shown once) and the end of the old key's grace. */
  public record Rotated(String signingSecret, Instant previousValidUntil) {

    @Override
    public String toString() {
      return "Rotated[previousValidUntil=" + previousValidUntil + "]";
    }
  }

  /** The channels, by name. */
  public List<Summary> list() {
    Instant now = clock.instant();
    String engineId = senders.snmpLocalEngineId();
    return channels.list(now, MAX_CHANNELS + 1).stream().map(r -> summary(r, engineId)).toList();
  }

  /** Creates a channel. */
  public Created create(CreateCommand command, Actor actor) {
    if (command.type() == null || command.type().isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("type", "required");
    }
    // An unknown type (a script runner among them, C-315) is a refused value: 422 (18 A.28).
    ChannelType type =
        ChannelType.of(command.type())
            .orElseThrow(() -> ChannelSettings.invalid("type", "invalid"));
    String name = name(command.name(), true);
    ChannelInput input = command.input();
    if (!type.classifiedRetry() && input.hasTypeFields()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("type", "fields_not_supported");
    }
    ChannelSettings.Parsed parsed = parse(type, input, null);
    ChannelConfig config = parsed.config();
    if (input.secret() != null && type != ChannelType.WEBHOOK && type != ChannelType.TELEGRAM) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("secret", "not_supported");
    }
    if (type == ChannelType.WEBHOOK && input.secret() != null && !validSecret(input.secret())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("secret", "invalid");
    }
    requireKey();
    Instant now = clock.instant();
    if (channels.list(now, MAX_CHANNELS + 1).size() >= MAX_CHANNELS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("channels", "max_" + MAX_CHANNELS);
    }
    UUID id = UUID.randomUUID();
    String generated = null;
    SigningKeyRow key = null;
    if (type == ChannelType.WEBHOOK) {
      String secret = input.secret();
      if (secret == null) {
        generated = vault.newSecret();
        secret = generated;
      }
      key = vault.newKey(id, secret, now);
    } else if (type == ChannelType.TEMPLATED_WEBHOOK) {
      // Every templated webhook has a key, so that turning signing on later needs no new one; it is
      // shown once when signing is on from the start, otherwise through a rotation.
      String secret = vault.newSecret();
      key = vault.newKey(id, secret, now);
      if (config.template().sign()) {
        generated = secret;
      }
    }
    channels.insert(
        id,
        name,
        type.wire(),
        vault.encryptConfig(id, config),
        config.maskedJson(type, parsed.warnings()),
        now,
        key);
    Summary created = summary(channels.find(id, now).orElseThrow());
    audit.record(
        AuditEvent.CHANNEL_CREATED,
        actor,
        target(created),
        AuditResult.success(),
        null,
        Map.of("type", type.wire(), "target_masked", config.maskedTarget()));
    return new Created(created, generated);
  }

  /**
   * Renders a body template with the fixed sample values ({@link ChannelMessage#sample}) after the
   * save check (16 §8.8); nothing is sent.
   */
  public Preview preview(String contentType, String bodyTemplate, Boolean perItem) {
    if (contentType == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("content_type", "required");
    }
    BodyTemplate.Format format =
        BodyTemplate.Format.of(contentType)
            .orElseThrow(() -> ChannelSettings.invalid("content_type", "invalid"));
    BodyTemplate template = ChannelSettings.checkTemplate(bodyTemplate, format);
    String rendered =
        TemplatedWebhookChannel.bodies(
                template, Boolean.TRUE.equals(perItem), ChannelMessage.sample(null, publicUrl))
            .get(0);
    return new Preview(
        rendered, format.wire(), rendered.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
  }

  /** Changes the re-entered fields of a channel. */
  public Summary update(UUID id, UpdateCommand command, Actor actor) {
    ChannelInput input = command.input();
    if (command.name() == null
        && command.target() == null
        && command.allowHttp() == null
        && command.enabled() == null
        && input.secret() == null
        && !input.hasTypeFields()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The request changes nothing");
    }
    Instant now = clock.instant();
    ChannelRow row = find(id, now);
    ChannelType type = ChannelType.of(row.type()).orElseThrow();
    String name = command.name() == null ? null : name(command.name(), true);
    String envelope = null;
    String masked = null;
    Map<String, Object> changed = new LinkedHashMap<>();
    if (type.classifiedRetry()) {
      if (input.secret() != null
          || input.target() != null
          || input.allowHttp() != null
          || input.hasTypeFields()) {
        requireKey();
        ChannelConfig current = vault.decryptConfig(row);
        ChannelSettings.Parsed parsed = parse(type, input, current);
        envelope = vault.encryptConfig(id, parsed.config());
        masked = parsed.config().maskedJson(type, parsed.warnings());
        changed.put("fields", changedFields(input));
        if (type == ChannelType.TEMPLATED_WEBHOOK
            && parsed.config().template().sign()
            && row.signingKeys() == 0) {
          channels.rotateKey(id, vault.newKey(id, vault.newSecret(), now), now, now);
        }
      }
    } else if (input.secret() != null || input.hasTypeFields()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("type", "fields_not_supported");
    } else if (command.target() != null || command.allowHttp() != null) {
      requireKey();
      ChannelConfig config;
      if (command.target() != null) {
        config = config(type, command.target(), Boolean.TRUE.equals(command.allowHttp()));
        changed.put("target_masked", config.maskedTarget());
      } else {
        if (!type.urlTarget()) {
          throw new ApiException(ErrorCode.INVALID_REQUEST).detail("allow_http", "not_supported");
        }
        ChannelConfig current = vault.decryptConfig(row);
        config = ChannelConfig.url(current.url(), command.allowHttp());
        validator.validate(config.url(), config.allowHttp());
      }
      if (type.urlTarget()) {
        changed.put("allow_http", config.allowHttp());
      }
      envelope = vault.encryptConfig(id, config);
      masked = config.maskedJson(type);
    }
    if (name != null) {
      changed.put("name", name);
    }
    if (command.enabled() != null) {
      changed.put("enabled", command.enabled());
    }
    if (!channels.update(id, name, envelope, masked, command.enabled(), now)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    Summary updated = summary(find(id, now));
    audit.record(
        AuditEvent.CHANNEL_UPDATED, actor, target(updated), AuditResult.success(), null, changed);
    return updated;
  }

  /**
   * Deletes a channel; 409 while a rule, a notification policy (C-274) or a team's notification
   * settings (C-284 (5)) refer to it.
   */
  public void delete(UUID id, Actor actor) {
    Instant now = clock.instant();
    ChannelRow row = find(id, now);
    if (channels.referencedByRule(id)) {
      throw new ApiException(ErrorCode.INVALID_STATE, "A rule still uses this channel")
          .detail("channel", "referenced_by_rule");
    }
    if (channels.referencedByPolicy(id)) {
      throw new ApiException(
              ErrorCode.INVALID_STATE, "A notification policy still uses this channel")
          .detail("channel", "referenced_by_policy");
    }
    if (channels.referencedByTeam(id)) {
      throw new ApiException(
              ErrorCode.INVALID_STATE, "A team's notification settings use this channel")
          .detail("channel", "referenced_by_team");
    }
    if (!channels.softDelete(id, now)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    audit.record(
        AuditEvent.CHANNEL_DELETED,
        actor,
        new Target("channel", id.toString(), row.name()),
        AuditResult.success());
  }

  /**
   * Sends a test message through the same validation and client as a real delivery (SEC-51). A
   * blocked destination answers 422; any other failure is a result with {@code delivered = false}.
   */
  public TestResult test(UUID id, Actor actor) {
    Instant now = clock.instant();
    ChannelRow row = find(id, now);
    Target target = new Target("channel", id.toString(), row.name());
    NotificationChannel.OpenChannel open;
    try {
      open = vault.open(row, now);
    } catch (SecretUnavailableException e) {
      audit.record(
          AuditEvent.CHANNEL_TEST_SENT, actor, target, AuditResult.failure("secret_unavailable"));
      throw e;
    }
    long start = System.nanoTime();
    TestResult result;
    try {
      ChannelMessage message =
          open.type().classifiedRetry()
              ? ChannelMessage.sample(row.name(), publicUrl)
              : ChannelMessage.test(row.name(), publicUrl);
      NotificationChannel.Outcome outcome = senders.of(open.type()).send(open, message);
      result = new TestResult(true, outcome.statusCode(), outcome.durationMs(), null);
    } catch (DestinationBlockedException e) {
      audit.record(
          AuditEvent.CHANNEL_TEST_SENT,
          actor,
          target,
          AuditResult.rejected("destination_blocked:" + e.reason()));
      throw e;
    } catch (DeliveryException e) {
      result =
          new TestResult(false, e.statusCode(), (System.nanoTime() - start) / 1_000_000L, e.code());
    }
    audit.record(
        AuditEvent.CHANNEL_TEST_SENT,
        actor,
        target,
        result.delivered()
            ? AuditResult.success("status=" + result.statusCode())
            : AuditResult.failure(result.error()));
    return result;
  }

  /**
   * Rotates the signing key of a webhook or templated webhook channel (16 §8.4; PM question 4
   * path).
   */
  public Rotated rotateSigningKey(UUID id, Actor actor) {
    Instant now = clock.instant();
    ChannelRow row = find(id, now);
    if (!ChannelType.of(row.type()).orElseThrow().signable()) {
      throw new ApiException(ErrorCode.INVALID_STATE, "Only webhook channels have a signing key")
          .detail("type", "not_webhook");
    }
    requireKey();
    String secret = vault.newSecret();
    Instant graceEnd = now.plus(ROTATION_GRACE);
    if (!channels.rotateKey(id, vault.newKey(id, secret, now), now, graceEnd)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    audit.record(
        AuditEvent.CHANNEL_SIGNING_KEY_ROTATED,
        actor,
        new Target("channel", id.toString(), row.name()),
        AuditResult.success(),
        null,
        Map.of("previous_valid_until", graceEnd.toString()));
    return new Rotated(secret, graceEnd);
  }

  private ChannelRow find(UUID id, Instant now) {
    return channels.find(id, now).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private void requireKey() {
    if (!vault.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
  }

  /** The validated configuration of a create ({@code current} null) or change. */
  private ChannelSettings.Parsed parse(
      ChannelType type, ChannelInput input, ChannelConfig current) {
    return switch (type) {
      case TEAMS -> settings.teams(input, current);
      case TELEGRAM -> settings.telegram(input, current);
      case SNMP_TRAP -> settings.snmp(input, current);
      case TEMPLATED_WEBHOOK -> settings.template(input, current);
      case EMAIL, SLACK, WEBHOOK ->
          new ChannelSettings.Parsed(
              config(type, input.target(), Boolean.TRUE.equals(input.allowHttp())), List.of());
    };
  }

  /** The names of the fields a change gives (audit: names only, never values, 16 §8.6). */
  private static List<String> changedFields(ChannelInput in) {
    List<String> f = new java.util.ArrayList<>();
    String[] names = {
      "target",
      "secret",
      "allow_http",
      "chat_id",
      "api_base",
      "silent_warn",
      "host",
      "port",
      "version",
      "pdu",
      "community",
      "user",
      "security_level",
      "auth_protocol",
      "auth_passphrase",
      "priv_protocol",
      "priv_passphrase",
      "context_name",
      "base_oid",
      "method",
      "content_type",
      "headers",
      "body_template",
      "per_item",
      "success_match",
      "sign"
    };
    Object[] values = {
      in.target(),
      in.secret(),
      in.allowHttp(),
      in.chatId(),
      in.apiBase(),
      in.silentWarn(),
      in.host(),
      in.port(),
      in.version(),
      in.pdu(),
      in.community(),
      in.user(),
      in.securityLevel(),
      in.authProtocol(),
      in.authPassphrase(),
      in.privProtocol(),
      in.privPassphrase(),
      in.contextName(),
      in.baseOid(),
      in.method(),
      in.contentType(),
      in.headers(),
      in.bodyTemplate(),
      in.perItem(),
      in.successMatch(),
      in.sign()
    };
    for (int i = 0; i < names.length; i++) {
      if (values[i] != null) {
        f.add(names[i]);
      }
    }
    return f;
  }

  /** The configuration of a target, validated (422 for a blocked URL, 400 for bad recipients). */
  private ChannelConfig config(ChannelType type, String target, boolean allowHttp) {
    if (target == null || target.isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("target", "required");
    }
    if (type.urlTarget()) {
      String url = target.strip();
      validator.validate(url, allowHttp);
      return ChannelConfig.url(url, allowHttp);
    }
    List<String> recipients;
    try {
      recipients = ChannelMasking.parseRecipients(target);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("target", e.getMessage());
    }
    if (!senders.email().recipientsAllowed(recipients)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A recipient domain is not allowed")
          .detail("target", "recipient_domain_not_allowed");
    }
    return ChannelConfig.recipients(recipients);
  }

  private static String name(String value, boolean required) {
    if (value == null || value.isBlank()) {
      if (required) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
      }
      return null;
    }
    String name = value.strip();
    if (name.length() > MAX_NAME || name.chars().anyMatch(Character::isISOControl)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "invalid");
    }
    return name;
  }

  /** A caller's signing secret: 32 to 256 printable ASCII characters. */
  private static boolean validSecret(String secret) {
    return secret.length() >= 32
        && secret.length() <= 256
        && secret.chars().allMatch(c -> c > 0x20 && c < 0x7f);
  }

  private static Target target(Summary s) {
    return new Target("channel", s.id().toString(), s.name());
  }

  private Summary summary(ChannelRow row) {
    return summary(row, senders.snmpLocalEngineId());
  }

  /**
   * The API form of a stored channel: the masked copy only, never the envelope.
   *
   * @param localEngineId this server's SNMP engine ID shown with an SNMP trap channel, or null
   */
  static Summary summary(ChannelRow row, String localEngineId) {
    String masked = "****";
    boolean allowHttp = false;
    JsonNode settings = null;
    List<String> warnings = new java.util.ArrayList<>();
    try {
      JsonNode node = JSON.readTree(row.configMasked() == null ? "{}" : row.configMasked());
      masked = node.path("target").asString("****");
      allowHttp = node.path("allow_http").asBoolean(false);
      if (node.path("settings").isObject()) {
        settings = node.path("settings");
      }
      for (JsonNode w : node.path("warnings")) {
        warnings.add(w.asString());
      }
    } catch (RuntimeException e) {
      // a masked copy that does not parse shows as ****
    }
    ChannelType type = ChannelType.of(row.type()).orElse(ChannelType.WEBHOOK);
    if (type == ChannelType.SNMP_TRAP
        && settings instanceof tools.jackson.databind.node.ObjectNode o) {
      o = o.deepCopy();
      if (localEngineId != null) {
        o.put("local_engine_id", localEngineId);
      }
      settings = o;
    }
    boolean signing =
        switch (type) {
          case WEBHOOK -> row.signingKeys() > 0;
          case TEMPLATED_WEBHOOK ->
              row.signingKeys() > 0 && settings != null && settings.path("sign").asBoolean(false);
          default -> false;
        };
    return new Summary(
        row.id(),
        type,
        row.name(),
        masked,
        row.enabled(),
        row.status(),
        row.lastSuccessAt(),
        row.lastFailureAt(),
        row.consecutiveFailures(),
        signing,
        allowHttp,
        row.createdAt(),
        row.updatedAt(),
        settings,
        warnings);
  }
}
