/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The templated webhook (12 §5.14.2, 16 §8.8, ADR-0011 C-318): an operator's body template ({@link
 * BodyTemplate}) rendered with the notification's values, each escaped for the channel's format,
 * sent with {@code POST} or {@code PUT} to the stored URL, the operator's headers (secret ones only
 * from {@code config_enc}) and, when {@code sign} is set, {@code X-Argos-Signature}. The URL and
 * the headers never contain variables. This is how SMS, KakaoTalk notification and messenger relays
 * are connected: no vendor is built in (C-308).
 *
 * <p>{@code per_item}: one request per item (at most 20) instead of one per notification; a retry
 * resumes after the requests already accepted ({@link Progress}). Success is 2xx and, with {@code
 * success_match}, the literal in the response body (read up to 64 KB, never stored or logged).
 */
public final class TemplatedWebhookChannel implements NotificationChannel {

  /** Requests per notification with {@code per_item} at most. */
  public static final int MAX_PER_ITEM = AlertNotification.MAX_ITEMS;

  private final DestinationValidator validator;
  private final PinnedHttpClient http;
  private final Clock clock;

  public TemplatedWebhookChannel(
      DestinationValidator validator, PinnedHttpClient http, Clock clock) {
    this.validator = Objects.requireNonNull(validator, "validator");
    this.http = Objects.requireNonNull(http, "http");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public ChannelType type() {
    return ChannelType.TEMPLATED_WEBHOOK;
  }

  @Override
  public Outcome send(OpenChannel channel, ChannelMessage message) throws DeliveryException {
    return send(channel, message, new Progress());
  }

  @Override
  public Outcome send(OpenChannel channel, ChannelMessage message, Progress progress)
      throws DeliveryException {
    ChannelConfig.Template t = channel.config().template();
    if (t == null) {
      throw DeliveryException.permanent("secret_unavailable", null);
    }
    if (t.sign() && channel.signingSecrets().isEmpty()) {
      throw DeliveryException.permanent("no_signing_key", null);
    }
    BodyTemplate.Format format =
        BodyTemplate.Format.of(t.contentType())
            .orElseThrow(() -> DeliveryException.permanent("protocol_error", null));
    BodyTemplate template;
    List<String> bodies;
    try {
      template = BodyTemplate.parse(t.bodyTemplate(), format);
      bodies = bodies(template, t.perItem(), message);
    } catch (BodyTemplate.InvalidTemplateException e) {
      throw DeliveryException.permanent(
          "rendered_too_long".equals(e.reason()) ? "rendered_too_long" : "invalid_template", null);
    }
    Outcome last = null;
    for (int i = progress.accepted(); i < bodies.size(); i++) {
      last = request(channel, t, format, bodies.get(i).getBytes(StandardCharsets.UTF_8));
      progress.accept();
    }
    return last != null ? last : new Outcome(null, 0);
  }

  /** The bodies of a notification: one, or one per item with {@code per_item}. */
  static List<String> bodies(BodyTemplate template, boolean perItem, ChannelMessage message) {
    if (!perItem || message.items().isEmpty()) {
      return List.of(template.render(TemplateValues.of(message)));
    }
    List<AlertNotification.Item> items = message.items();
    int n = Math.min(MAX_PER_ITEM, items.size());
    String[] out = new String[n];
    for (int i = 0; i < n; i++) {
      out[i] = template.render(TemplateValues.of(message, items.get(i)));
    }
    return List.of(out);
  }

  private Outcome request(
      OpenChannel channel, ChannelConfig.Template t, BodyTemplate.Format format, byte[] body)
      throws DeliveryException {
    Destination destination =
        validator.validate(channel.config().url(), channel.config().allowHttp());
    Map<String, String> headers = new LinkedHashMap<>();
    for (ChannelConfig.Header h : t.headers()) {
      headers.put(h.name(), h.value());
    }
    if (t.sign()) {
      headers.put(
          WebhookSignature.HEADER,
          WebhookSignature.header(channel.signingSecrets(), clock.instant(), body));
    }
    boolean match = t.successMatch() != null && !t.successMatch().isEmpty();
    PinnedHttpClient.HttpResponse response =
        http.exchange(
            destination,
            new PinnedHttpClient.HttpRequest(
                t.method(), null, headers, format.mediaType(), body, match));
    int status = response.status();
    if (status >= 200 && status < 300) {
      if (match
          && !new String(response.body(), StandardCharsets.UTF_8).contains(t.successMatch())) {
        throw DeliveryException.permanent("success_match_failed", status);
      }
      return new Outcome(status, response.durationMs());
    }
    if (status >= 300 && status < 400) {
      throw DeliveryException.permanent("redirect", status);
    }
    throw DeliveryException.ofStatus("http_status", status, response.retryAfter());
  }
}
