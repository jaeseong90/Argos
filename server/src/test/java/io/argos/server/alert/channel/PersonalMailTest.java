/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.UserTarget;
import io.argos.server.alert.api.ChannelHealthEvent;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.Contact;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.Membership;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/**
 * The send-time checks of personal alert e-mails (ADR-0010 C-284 (6), SEC-96) with stubbed storage:
 * who is skipped and why, one mail per address, the per-address cap and its one self alert.
 */
@Tag("req:F-S27")
@Tag("req:SEC-96")
class PersonalMailTest {

  private static final int APP = 42;
  private static final UUID TEAM = UUID.randomUUID();

  private final AudienceRepository people = mock(AudienceRepository.class);
  private final AppAccessPolicy access = mock(AppAccessPolicy.class);
  private final SmtpClient client = mock(SmtpClient.class);
  private final List<Object> events = new CopyOnWriteArrayList<>();
  private final ApplicationEventPublisher publisher = events::add;
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  private static ArgosProperties.Alert.Smtp smtp(String host, List<String> domains) {
    return new ArgosProperties.Alert.Smtp(
        host,
        587,
        null,
        null,
        null,
        ArgosProperties.Alert.Smtp.StartTls.REQUIRED,
        true,
        false,
        domains,
        "argos@example.test");
  }

  private PersonalMail mail(String host, List<String> domains, int cap) {
    EmailChannel email =
        new EmailChannel(smtp(host, domains), "https://argos.example.test", client);
    return new PersonalMail(people, access, email, meters, publisher, new AddressRateLimiter(cap));
  }

  private static AlertNotification notification(Integer appId, UserTarget... users) {
    AlertNotification sample = ChannelMessageTest.sample();
    return new AlertNotification(
        new AlertNotification.Group(appId, "shop", "prod", AlertNotification.Severity.WARN),
        sample.kind(),
        sample.items(),
        sample.omitted(),
        sample.title(),
        sample.body(),
        AlertNotification.Recipients.of(List.of(), Map.of(), List.of(users)),
        sample.eventIds());
  }

  private double skipped(String reason) {
    var c = meters.find("argos.alert.user.notifications.skipped").tag("reason", reason).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  @DisplayName(
      "T-SV-071j at the send a user is skipped when inactive, without an address, no longer a"
          + " member of the team it was notified for, unable to see the application, outside the"
          + " allowed domains or sharing an address already mailed; the rest get one mail each")
  void sendTimeChecks() {
    UUID ok = UUID.randomUUID();
    UUID inactive = UUID.randomUUID();
    UUID noEmail = UUID.randomUUID();
    UUID formerMember = UUID.randomUUID();
    UUID noAccess = UUID.randomUUID();
    UUID sameAddress = UUID.randomUUID();
    UUID otherDomain = UUID.randomUUID();
    UUID member = UUID.randomUUID();
    UUID unknown = UUID.randomUUID();
    when(people.contacts(anyCollection()))
        .thenReturn(
            Map.of(
                ok, new Contact(ok, "ok@example.test", true, false),
                inactive, new Contact(inactive, "in@example.test", false, true),
                noEmail, new Contact(noEmail, " ", true, true),
                formerMember, new Contact(formerMember, "fm@example.test", true, true),
                noAccess, new Contact(noAccess, "na@example.test", true, false),
                sameAddress, new Contact(sameAddress, " OK@Example.test ", true, false),
                otherDomain, new Contact(otherDomain, "x@elsewhere.test", true, true),
                member, new Contact(member, "member@example.test", true, false)));
    when(people.memberships(anyCollection(), anyCollection()))
        .thenReturn(Set.of(new Membership(TEAM, member)));
    when(access.canUserSeeApp(any(), anyInt())).thenReturn(true);
    when(access.canUserSeeApp(eq(noAccess), anyInt())).thenReturn(false);

    PersonalMail mail = mail("smtp.example.test", List.of("example.test"), 60);
    List<PersonalMail.Mail> out =
        mail.plan(
            notification(
                APP,
                new UserTarget(ok, null),
                new UserTarget(unknown, null),
                new UserTarget(inactive, null),
                new UserTarget(noEmail, null),
                new UserTarget(formerMember, TEAM),
                new UserTarget(noAccess, null),
                new UserTarget(sameAddress, null),
                new UserTarget(otherDomain, null),
                new UserTarget(member, TEAM)),
            Instant.now());

    assertThat(out).extracting(PersonalMail.Mail::userId).containsExactly(ok, member);
    assertThat(out.get(1).targetKind()).isEqualTo("team");
    assertThat(out.get(1).targetId()).isEqualTo(TEAM);
    assertThat(out.get(0).targetKind()).isEqualTo("user");
    assertThat(out.get(0).toString()).doesNotContain("@");
    assertThat(skipped("user_inactive")).isEqualTo(2);
    assertThat(skipped("no_email")).isEqualTo(1);
    assertThat(skipped("not_member")).isEqualTo(1);
    assertThat(skipped("no_access")).isEqualTo(1);
    assertThat(skipped("duplicate_address")).isEqualTo(1);
    assertThat(skipped("recipient_not_allowed")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-071j a server self alert reaches only administrators and all-scope users; without an"
          + " SMTP server nobody is mailed and every user counts as smtp_not_configured")
  void serverAlertsAndNoSmtp() {
    UUID all = UUID.randomUUID();
    UUID listed = UUID.randomUUID();
    when(people.contacts(anyCollection()))
        .thenReturn(
            Map.of(
                all, new Contact(all, "all@example.test", true, true),
                listed, new Contact(listed, "listed@example.test", true, false)));
    PersonalMail mail = mail("smtp.example.test", List.of(), 60);
    assertThat(mail.smtpConfigured()).isTrue();
    assertThat(
            mail.plan(
                notification(null, new UserTarget(all, null), new UserTarget(listed, null)),
                Instant.now()))
        .extracting(PersonalMail.Mail::userId)
        .containsExactly(all);
    assertThat(skipped("no_access")).isEqualTo(1);

    PersonalMail none = mail(null, List.of(), 60);
    assertThat(none.smtpConfigured()).isFalse();
    assertThat(
            none.plan(
                notification(APP, new UserTarget(all, null), new UserTarget(listed, null)),
                Instant.now()))
        .isEmpty();
    assertThat(skipped("smtp_not_configured")).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-071e a capped address drops the mail (counted), raises the channel_failure self alert"
          + " once for the pseudo channel and resolves it after an hour without a cap")
  void capRaisesOneSelfAlert() {
    UUID u = UUID.randomUUID();
    UUID v = UUID.randomUUID();
    when(people.contacts(anyCollection()))
        .thenReturn(
            Map.of(
                u, new Contact(u, "u@example.test", true, true),
                v, new Contact(v, "v@example.test", true, true)));
    when(access.canUserSeeApp(any(), anyInt())).thenReturn(true);
    PersonalMail mail = mail("smtp.example.test", List.of(), 2);
    Instant t0 = Instant.parse("2026-12-05T00:00:00Z");
    for (int i = 0; i < 2; i++) {
      assertThat(mail.plan(notification(APP, new UserTarget(u, null)), t0.plusSeconds(i)))
          .hasSize(1);
    }
    assertThat(mail.plan(notification(APP, new UserTarget(u, null)), t0.plusSeconds(5))).isEmpty();
    assertThat(mail.plan(notification(APP, new UserTarget(u, null)), t0.plusSeconds(6))).isEmpty();
    assertThat(mail.plan(notification(APP, new UserTarget(v, null)), t0.plusSeconds(7)))
        .as("another address")
        .hasSize(1);
    assertThat(skipped("rate_limited")).isEqualTo(2);
    assertThat(events)
        .singleElement()
        .satisfies(
            e -> {
              ChannelHealthEvent h = (ChannelHealthEvent) e;
              assertThat(h.channelId()).isEqualTo(PersonalMail.RATE_LIMIT_CHANNEL);
              assertThat(h.failing()).isTrue();
              assertThat(h.name()).isEqualTo(PersonalMail.RATE_LIMIT_NAME);
            });

    mail.release(t0.plusSeconds(6).plusSeconds(3_599).toEpochMilli());
    assertThat(events).as("still within the hour").hasSize(1);
    mail.release(t0.plusSeconds(6).plusSeconds(3_600).toEpochMilli());
    assertThat(events).hasSize(2);
    assertThat(((ChannelHealthEvent) events.get(1)).failing()).isFalse();
  }
}
