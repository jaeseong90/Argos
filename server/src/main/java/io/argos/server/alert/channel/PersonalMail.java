/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.UserTarget;
import io.argos.server.alert.api.ChannelHealthEvent;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.Sensitive;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.Contact;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.Membership;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The e-mails of the users of a notification (ADR-0010 C-284 (5), (6), 06 SEC-96): a team's members
 * with member e-mail on, a policy's users and the personal subscriptions.
 *
 * <p>At the send ({@link #plan}) every user is checked again and skipped (counted in {@code
 * argos_alert_user_notifications_skipped_total{reason}}) when:
 *
 * <ul>
 *   <li>{@code smtp_not_configured}: the server has no SMTP server ({@code argos.alert.smtp.host});
 *   <li>{@code user_inactive}: the user is disabled, deleted or unknown;
 *   <li>{@code no_email}: the user has no address;
 *   <li>{@code not_member}: the user was a target as a team member and is not one any more;
 *   <li>{@code no_access}: the user may not see the alert's application now ({@link
 *       AppAccessPolicy#canUserSeeApp}; a server self alert needs an administrator or an {@code
 *       all} scope);
 *   <li>{@code duplicate_address}: another user of the notification has the same address;
 *   <li>{@code recipient_not_allowed}: the address is outside {@code allowed-recipient-domains};
 *   <li>{@code rate_limited}: the address got {@value AddressRateLimiter#MAX_PER_HOUR} mails in the
 *       last hour. The first such drop raises the {@code channel_failure} self alert once for the
 *       pseudo channel {@link #RATE_LIMIT_CHANNEL} (to every enabled channel); it resolves when no
 *       address was capped for an hour.
 * </ul>
 *
 * The address is read from {@code users.email} here, handed to the SMTP client only and never
 * logged, stored in a delivery row or put in an audit record.
 */
@Component
public class PersonalMail {

  /**
   * The pseudo channel id of the per-address cap's self alert ({@code channel_failure} unit {@code
   * channel:<id>}); no channel row has it.
   */
  public static final UUID RATE_LIMIT_CHANNEL =
      UUID.fromString("00000000-0000-4000-8000-00000000c284");

  /** The name the self alert names (the unit's target name). */
  public static final String RATE_LIMIT_NAME = "Personal e-mail (rate limit)";

  /** The {@code channel} label of personal mails in {@code argos_notifications_total}. */
  public static final String METER_CHANNEL = "user_email";

  private static final Logger LOG = LoggerFactory.getLogger(PersonalMail.class);

  private static final long HOUR_MS = 3_600_000L;

  private final AudienceRepository people;
  private final AppAccessPolicy access;
  private final EmailChannel email;
  private final MeterRegistry meters;
  private final ApplicationEventPublisher events;
  private final AddressRateLimiter limiter;
  private final AtomicBoolean capAlert = new AtomicBoolean();
  private final AtomicLong lastCapMs = new AtomicLong(Long.MIN_VALUE / 2);

  @Autowired
  public PersonalMail(
      AudienceRepository people,
      AppAccessPolicy access,
      ChannelSenders senders,
      MeterRegistry meters,
      ApplicationEventPublisher events) {
    this(people, access, senders.email(), meters, events, new AddressRateLimiter());
  }

  /** A sender with an explicit limiter (tests). */
  PersonalMail(
      AudienceRepository people,
      AppAccessPolicy access,
      EmailChannel email,
      MeterRegistry meters,
      ApplicationEventPublisher events,
      AddressRateLimiter limiter) {
    this.people = Objects.requireNonNull(people, "people");
    this.access = Objects.requireNonNull(access, "access");
    this.email = Objects.requireNonNull(email, "email");
    this.meters = Objects.requireNonNull(meters, "meters");
    this.events = Objects.requireNonNull(events, "events");
    this.limiter = Objects.requireNonNull(limiter, "limiter");
  }

  /**
   * One mail to send. {@link #toString()} leaves the address out.
   *
   * @param userId the user
   * @param targetKind {@code team} or {@code user} ({@code notification_deliveries.target_kind})
   * @param targetId the team or the user
   * @param address the address (personal data: only handed to the SMTP client)
   */
  public record Mail(UUID userId, String targetKind, UUID targetId, @Sensitive String address) {

    @Override
    public String toString() {
      return "Mail[user=" + userId + ", target=" + targetKind + ":" + targetId + "]";
    }
  }

  /** Whether the server can send mail ({@code argos.alert.smtp.host} is set). */
  public boolean smtpConfigured() {
    return email.configured();
  }

  /**
   * The mails of the notification's users now: one per distinct address, in target order. Skipped
   * users are counted by reason; nothing is recorded for them.
   */
  public List<Mail> plan(AlertNotification n, Instant now) {
    return plan(n, now, false);
  }

  /**
   * {@link #plan} for the members of the teams of an incident without an application (ADR-0011
   * C-337, SEC-144): a member sees such an incident through the team, so membership is the access
   * check; a user target without a team still needs every application.
   */
  public List<Mail> planTeamIncident(AlertNotification n, Instant now) {
    return plan(n, now, true);
  }

  private List<Mail> plan(AlertNotification n, Instant now, boolean teamIncident) {
    List<UserTarget> users = n.recipients().users();
    if (users.isEmpty()) {
      return List.of();
    }
    release(now.toEpochMilli());
    if (!email.configured()) {
      skipped("smtp_not_configured", users.size());
      return List.of();
    }
    Set<UUID> ids = new LinkedHashSet<>();
    Set<UUID> teams = new HashSet<>();
    for (UserTarget u : users) {
      ids.add(u.userId());
      if (u.teamId() != null) {
        teams.add(u.teamId());
      }
    }
    Map<UUID, Contact> contacts = people.contacts(ids);
    Set<Membership> members = teams.isEmpty() ? Set.of() : people.memberships(teams, ids);
    Integer appId = n.group().appId();
    Set<String> addresses = new HashSet<>();
    List<Mail> out = new ArrayList<>();
    for (UserTarget u : users) {
      Contact c = contacts.get(u.userId());
      String reason = check(u, c, members, appId, teamIncident);
      if (reason != null) {
        skipped(reason, 1);
        continue;
      }
      Mail mail = mail(u, c, addresses, now.toEpochMilli());
      if (mail != null) {
        out.add(mail);
      }
    }
    return out;
  }

  /** One attempt of a mail. */
  public NotificationChannel.Outcome send(Mail mail, ChannelMessage message)
      throws DeliveryException {
    return email.sendTo(mail.address(), message);
  }

  /**
   * Resolves the self alert of the cap when no address was capped for an hour (called by every plan
   * and by the notifier every minute).
   */
  public void release(long nowMs) {
    if (capAlert.get()
        && nowMs - lastCapMs.get() >= HOUR_MS
        && capAlert.compareAndSet(true, false)) {
      LOG.info("Personal alert e-mails are no longer rate limited");
      events.publishEvent(
          new ChannelHealthEvent(
              RATE_LIMIT_CHANNEL, RATE_LIMIT_NAME, "email", false, Instant.ofEpochMilli(nowMs)));
    }
  }

  /** The skip reason of a user, or null when it may get the mail (the address is not read here). */
  private String check(
      UserTarget u, Contact c, Set<Membership> members, Integer appId, boolean teamIncident) {
    if (c == null || !c.active()) {
      return "user_inactive";
    }
    if (!c.hasEmail()) {
      return "no_email";
    }
    if (u.teamId() != null && !members.contains(new Membership(u.teamId(), u.userId()))) {
      return "not_member";
    }
    boolean visible =
        appId == null
            ? c.seesAll() || (teamIncident && u.teamId() != null)
            : access.canUserSeeApp(u.userId(), appId);
    return visible ? null : "no_access";
  }

  /** The mail of a checked user, or null when its address is skipped (counted). */
  private Mail mail(UserTarget u, Contact c, Set<String> addresses, long nowMs) {
    String address = c.email().strip();
    if (!addresses.add(address.toLowerCase(Locale.ROOT))) {
      skipped("duplicate_address", 1);
      return null;
    }
    if (!email.recipientsAllowed(List.of(address))) {
      skipped("recipient_not_allowed", 1);
      return null;
    }
    if (!limiter.tryAcquire(address, nowMs)) {
      skipped("rate_limited", 1);
      capped(nowMs);
      return null;
    }
    return new Mail(u.userId(), u.targetKind(), u.targetId(), address);
  }

  private void capped(long nowMs) {
    lastCapMs.set(nowMs);
    counter("dropped").increment();
    if (capAlert.compareAndSet(false, true)) {
      LOG.warn(
          "Personal alert e-mails are dropped: an address got {} mails within an hour",
          AddressRateLimiter.MAX_PER_HOUR);
      events.publishEvent(
          new ChannelHealthEvent(
              RATE_LIMIT_CHANNEL, RATE_LIMIT_NAME, "email", true, Instant.ofEpochMilli(nowMs)));
    }
  }

  private void skipped(String reason, int n) {
    Counter.builder("argos.alert.user.notifications.skipped")
        .description(
            "Users of alert notifications that got no e-mail, by reason (ADR-0010 C-284 (6))")
        .tag("reason", reason)
        .register(meters)
        .increment(n);
  }

  private Counter counter(String result) {
    return Counter.builder("argos.notifications")
        .description("Notification deliveries by channel type and result")
        .tag("channel", METER_CHANNEL)
        .tag("result", result)
        .register(meters);
  }
}
