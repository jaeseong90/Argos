/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Item;
import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Shared pieces of the unit tests of the channel types of ADR-0011 C-315 (JP0-CHANNELS): messages
 * of n items and a validator stub that pins every URL to a loopback receiver (the real validation
 * is {@code DestinationValidatorTest} and the security suite).
 */
final class NewChannelFixtures {

  private NewChannelFixtures() {}

  /** A client with a 2-second limit. */
  static PinnedHttpClient http() {
    return new PinnedHttpClient(new ChannelTls((Path) null), Duration.ofSeconds(2), "Argos/test");
  }

  /** A validator that pins every URL to {@code receiver}, keeping the URL's path and query. */
  static DestinationValidator pinningTo(FakeWebhookReceiver receiver) {
    DestinationValidator v = mock(DestinationValidator.class);
    when(v.validate(anyString(), anyBoolean()))
        .thenAnswer(
            inv -> {
              URI uri = URI.create(inv.getArgument(0, String.class));
              return new Destination(
                  uri,
                  uri.getHost(),
                  receiver.port(),
                  false,
                  List.of(InetAddress.getLoopbackAddress()),
                  InetAddress.getLoopbackAddress());
            });
    return v;
  }

  /** An item with the full set of variables. */
  static Item item(int i, Kind kind, Severity severity) {
    Map<String, String> v = new LinkedHashMap<>();
    v.put("app", "shop");
    v.put("env", "prod");
    v.put("instance", "web-0" + i + ":8080");
    v.put("metric", "response_time_p95");
    v.put("value", "1200" + i + " ms");
    v.put("threshold", "10000 ms");
    v.put("severity", severity.wire());
    v.put("duration", "5m");
    v.put("started_at", "2026-11-23 10:02:03 +09:00");
    v.put("link", "https://argos.example.test/alerts?alert=" + i);
    v.put("ack_link", "https://argos.example.test/alerts?alert=" + i + "&action=ack");
    v.put("rule", "p95 latency");
    return new Item(
        UUID.nameUUIDFromBytes(("event-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        UUID.nameUUIDFromBytes("rule".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        kind,
        severity,
        Instant.parse("2026-11-23T01:02:03Z"),
        v,
        "shop/prod web-0" + i + " p95 1200" + i + " ms >= 10000 ms for 5m",
        Map.of("team", "payments", "app", "shop"));
  }

  /** A message of {@code n} items (plus {@code omitted}) of one kind and severity. */
  static ChannelMessage message(int n, int omitted, Kind kind, Severity severity) {
    List<Item> items = new ArrayList<>();
    for (int i = 1; i <= n; i++) {
      items.add(item(i, kind, severity));
    }
    return new ChannelMessage(
        kind.name().toLowerCase(java.util.Locale.ROOT),
        severity.wire(),
        3,
        "shop",
        "prod",
        "shop/prod: p95 latency " + severity.wire(),
        "shop/prod p95 above the threshold",
        items,
        omitted,
        items.isEmpty() ? null : items.get(0).variables().get("link"),
        Map.of("team", "payments"),
        kind == Kind.RESOLVED ? null : "https://argos.example.test/alerts?alert=1&action=ack",
        null);
  }

  /** An open channel of a type with a configuration. */
  static NotificationChannel.OpenChannel open(ChannelType type, ChannelConfig config) {
    return new NotificationChannel.OpenChannel(
        UUID.randomUUID(), "ops", type, config, List.of("k".repeat(43)));
  }

  /** The alert severities. */
  static final AlertNotification.Severity CRITICAL = Severity.CRITICAL;
}
