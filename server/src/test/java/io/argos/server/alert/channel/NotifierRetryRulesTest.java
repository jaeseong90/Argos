/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.alert.channel.DeliveryRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * T-SV-369a, b (12 §5.14.2, C-315) with stubbed storage: the channel types of ADR-0011 retry only
 * 408, 429, 5xx, connection failures and time-outs; a 429 waits for its {@code Retry-After} up to
 * 30 seconds; any other failure ends the delivery at the first attempt.
 */
@Tag("req:C-315")
class NotifierRetryRulesTest {

  private static final List<Duration> DELAYS =
      List.of(Duration.ofMillis(40), Duration.ofMillis(40), Duration.ofMillis(40));

  private final ChannelRepository channels = mock(ChannelRepository.class);
  private final DeliveryRepository deliveries = mock(DeliveryRepository.class);
  private final ChannelVault vault = mock(ChannelVault.class);
  private final ChannelSenders senders = mock(ChannelSenders.class);
  private final List<Instant> attempts = new CopyOnWriteArrayList<>();
  private Notifier notifier;
  private final UUID id = UUID.randomUUID();
  private final List<UUID> rows = List.of(UUID.randomUUID());

  @AfterEach
  void stop() {
    if (notifier != null) {
      notifier.shutdown();
    }
  }

  private void start(ChannelType type, Supplier<DeliveryException> failure) throws Exception {
    ChannelRow row =
        new ChannelRow(
            id,
            "ops",
            type.wire(),
            "v1:x",
            "{}",
            true,
            "ok",
            0,
            null,
            null,
            Instant.now(),
            Instant.now(),
            0);
    when(channels.find(eq(id), any())).thenReturn(Optional.of(row));
    when(vault.open(eq(row), any()))
        .thenReturn(
            new NotificationChannel.OpenChannel(
                id, "ops", type, ChannelConfig.url("https://x.test/h", false), List.of()));
    when(deliveries.insertPending(
            anyList(), eq(id), any(), eq("channel"), eq(id), isNull(), isNull(), any()))
        .thenReturn(rows);
    when(channels.recordFailure(eq(id), any(), anyInt()))
        .thenReturn(Optional.of(new ChannelRepository.HealthChange("ok", "ok", 1)));
    NotificationChannel sender =
        new NotificationChannel() {
          @Override
          public ChannelType type() {
            return type;
          }

          @Override
          public Outcome send(OpenChannel channel, ChannelMessage message)
              throws DeliveryException {
            attempts.add(Instant.now());
            throw failure.get();
          }
        };
    when(senders.of(type)).thenReturn(sender);
    notifier =
        new Notifier(
            channels,
            deliveries,
            vault,
            senders,
            e -> {},
            new SimpleMeterRegistry(),
            Clock.systemUTC(),
            DELAYS);
    AlertNotification sample = ChannelMessageTest.sample();
    notifier.submit(
        new AlertNotification(
            sample.group(),
            sample.kind(),
            sample.items(),
            0,
            sample.title(),
            sample.body(),
            AlertNotification.Recipients.of(List.of(id)),
            sample.eventIds()));
  }

  @ParameterizedTest(name = "T-SV-369a HTTP {0} is retried 3 times")
  @ValueSource(ints = {408, 500, 502, 503})
  void retried(int status) throws Exception {
    start(ChannelType.TEAMS, () -> DeliveryException.ofStatus("http_status", status, null));
    await().atMost(5, TimeUnit.SECONDS).until(() -> attempts.size() == 4);
    verify(deliveries, org.mockito.Mockito.timeout(2000))
        .recordAttempt(eq(rows), eq(4), eq("failed"), eq(status), eq("http_status"), any());
  }

  @Test
  @DisplayName("T-SV-369a a connection failure and a time-out are retried")
  void transportRetried() throws Exception {
    start(
        ChannelType.TEMPLATED_WEBHOOK,
        () -> DeliveryException.transientFailure("connect_failed", null));
    await().atMost(5, TimeUnit.SECONDS).until(() -> attempts.size() == 4);
  }

  @ParameterizedTest(name = "T-SV-369b HTTP {0} fails at the first attempt")
  @ValueSource(ints = {400, 401, 403, 404, 410})
  void notRetried(int status) throws Exception {
    start(ChannelType.TELEGRAM, () -> DeliveryException.ofStatus("http_status", status, null));
    verify(deliveries, org.mockito.Mockito.timeout(2000))
        .recordAttempt(eq(rows), eq(1), eq("failed"), eq(status), eq("http_status"), any());
    Thread.sleep(300);
    assertThat(attempts).hasSize(1);
  }

  @Test
  @DisplayName("T-SV-369b a refused answer (success literal missing) fails at once")
  void permanentFailure() throws Exception {
    start(
        ChannelType.TEMPLATED_WEBHOOK,
        () -> DeliveryException.permanent("success_match_failed", 200));
    verify(deliveries, org.mockito.Mockito.timeout(2000))
        .recordAttempt(eq(rows), eq(1), eq("failed"), eq(200), eq("success_match_failed"), any());
  }

  @Test
  @DisplayName("T-SV-369a a 429 with Retry-After of at most 30 s waits that long before the retry")
  void retryAfterWaited() throws Exception {
    start(
        ChannelType.TELEGRAM,
        () -> DeliveryException.throttled("http_status", 429, Duration.ofMillis(700)));
    await().atMost(10, TimeUnit.SECONDS).until(() -> attempts.size() >= 2);
    assertThat(Duration.between(attempts.get(0), attempts.get(1)))
        .isGreaterThanOrEqualTo(Duration.ofMillis(650));
  }

  @Test
  @DisplayName("T-SV-369a a 429 asking for more than 30 s fails the delivery without waiting")
  void retryAfterTooLong() throws Exception {
    start(
        ChannelType.TEAMS,
        () -> DeliveryException.throttled("http_status", 429, Duration.ofSeconds(31)));
    verify(deliveries, org.mockito.Mockito.timeout(2000))
        .recordAttempt(eq(rows), eq(1), eq("failed"), eq(429), eq("http_status"), any());
    assertThat(attempts).hasSize(1);
  }

  @Test
  @DisplayName("the WO-25 types keep retrying every failure (12 §5.5)")
  void legacyUnchanged() throws Exception {
    start(ChannelType.WEBHOOK, () -> DeliveryException.ofStatus("http_status", 404, null));
    await().atMost(5, TimeUnit.SECONDS).until(() -> attempts.size() == 4);
  }
}
