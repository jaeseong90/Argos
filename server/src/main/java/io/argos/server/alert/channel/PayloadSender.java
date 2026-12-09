/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.config.ArgosProperties;
import io.argos.server.config.ServerBuild;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Sends a payload that is not an alert notification (scheduled reports, ADR-0010 C-275 (4)) to a
 * notification channel with the same rules as the alert channels: the destination validated again
 * before every send and the connection pinned to the validated address (16 §8.1, SEC-51), webhook
 * bodies signed with {@code X-Argos-Signature} by every valid key (16 §8.4, SEC-53), mail through
 * the configured SMTP server with its recipient domain, account and TLS policy (16 §8.5, SEC-54).
 * Retries and the record of each attempt belong to the caller.
 */
@Component
public class PayloadSender {

  private final DestinationValidator validator;
  private final PinnedHttpClient http;
  private final ChannelSenders senders;
  private final Clock clock;

  public PayloadSender(
      ArgosProperties properties,
      DestinationValidator validator,
      ChannelTls tls,
      ChannelSenders senders,
      ServerBuild build,
      Clock clock) {
    this.validator = Objects.requireNonNull(validator, "validator");
    this.senders = Objects.requireNonNull(senders, "senders");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.http =
        new PinnedHttpClient(
            tls, properties.alert().webhook().timeout(), "Argos/" + build.version());
  }

  /**
   * A payload in the three channel formats.
   *
   * @param webhookJson the webhook body (JSON, sent as UTF-8)
   * @param slackJson the Slack incoming webhook body (JSON, sent as UTF-8)
   * @param mailSubject the mail subject
   * @param mailText the plain text mail body
   * @param mailHtml the HTML alternative (every value escaped by the caller)
   */
  public record Payload(
      String webhookJson, String slackJson, String mailSubject, String mailText, String mailHtml) {}

  /**
   * Sends {@code payload} to {@code channel} in the channel's format.
   *
   * @return the status code (HTTP status or SMTP reply) and duration of an accepted delivery
   * @throws DeliveryException when the destination did not accept it
   * @throws DestinationBlockedException when the destination fails validation now
   */
  public NotificationChannel.Outcome send(NotificationChannel.OpenChannel channel, Payload payload)
      throws DeliveryException {
    return switch (channel.type()) {
      case WEBHOOK -> webhook(channel, payload.webhookJson().getBytes(StandardCharsets.UTF_8));
      case SLACK -> post(channel, Map.of(), payload.slackJson().getBytes(StandardCharsets.UTF_8));
      case EMAIL ->
          senders
              .email()
              .sendAlternative(
                  channel, payload.mailSubject(), payload.mailText(), payload.mailHtml());
      case TEAMS, TELEGRAM -> senders.of(channel.type()).send(channel, report(payload));
      // A body template and an EMS trap are alert formats (12 §5.14.2): no report body to send.
      case TEMPLATED_WEBHOOK, SNMP_TRAP ->
          throw DeliveryException.permanent("channel_not_supported", null);
    };
  }

  /** A report as a message without items: its mail subject and plain text (Teams, Telegram). */
  private static ChannelMessage report(Payload payload) {
    return new ChannelMessage(
        "report",
        "warn",
        null,
        null,
        null,
        payload.mailSubject(),
        payload.mailText(),
        java.util.List.of(),
        0,
        null);
  }

  private NotificationChannel.Outcome webhook(NotificationChannel.OpenChannel channel, byte[] body)
      throws DeliveryException {
    if (channel.signingSecrets().isEmpty()) {
      throw new DeliveryException("no_signing_key");
    }
    String signature = WebhookSignature.header(channel.signingSecrets(), clock.instant(), body);
    return post(channel, Map.of(WebhookSignature.HEADER, signature), body);
  }

  private NotificationChannel.Outcome post(
      NotificationChannel.OpenChannel channel, Map<String, String> headers, byte[] body)
      throws DeliveryException {
    Destination destination =
        validator.validate(channel.config().url(), channel.config().allowHttp());
    PinnedHttpClient.HttpOutcome outcome =
        http.post(destination, headers, "application/json", body);
    return new NotificationChannel.Outcome(outcome.status(), outcome.durationMs());
  }
}
