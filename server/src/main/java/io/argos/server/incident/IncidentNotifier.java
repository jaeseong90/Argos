/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.channel.ChannelMessage;
import io.argos.server.alert.channel.ChannelSenders;
import io.argos.server.alert.channel.ChannelVault;
import io.argos.server.alert.channel.DeliveryException;
import io.argos.server.alert.channel.DestinationBlockedException;
import io.argos.server.alert.channel.NotificationChannel;
import io.argos.server.alert.channel.PersonalMail;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.TestingHooks;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.TeamRow;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.incident.IncidentRepository;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineInsert;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The notifications of incidents (ADR-0010 C-285 (8)): at the declaration, a severity change and a
 * status change, to the channels picked at the declaration and to the notification settings of the
 * teams owning the linked applications (C-284 (5): their channels and, with member e-mail, their
 * members), each channel and each address once. Maintenance windows and mutes do not hold them.
 *
 * <p>Delivery reuses the channel path of the alert notifier ({@link ChannelVault}, {@link
 * ChannelSenders}: the same destination checks, TLS and signatures) and the personal mail path
 * ({@link PersonalMail}: the access check of the member at the send, one mail per address, 60 mails
 * per address and hour). The message holds incident fields only (number, title, severity, status,
 * commander, application names, impact text, link): no collected data (SEC-39). Runs on its own
 * thread ({@code argos-incident-notify}), never on a request thread; a delivery is tried three
 * times (now, then after the alert notifier's first two retry waits). When every target is done,
 * one {@code notification} row with the counts and the failed channels goes to the incident's
 * timeline.
 *
 * <p>A team with the minimum severity {@code critical} receives SEV1 and SEV2 incidents only; a
 * team without resolved notices does not receive the resolution.
 */
@Component
public class IncidentNotifier {

  /** Why a notification is sent. */
  public enum Reason {
    /** The incident was declared. */
    DECLARED,
    /** Its severity changed. */
    SEVERITY,
    /** Its status changed (stable, resolved, reopened). */
    STATUS;

    /** The wire value. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private static final Logger LOG = LoggerFactory.getLogger(IncidentNotifier.class);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final IncidentRepository incidents;
  private final AudienceRepository people;
  private final ChannelRepository channels;
  private final ChannelVault vault;
  private final ChannelSenders senders;
  private final PersonalMail mail;
  private final MeterRegistry meters;
  private final Clock clock;
  private final ZoneId zone;
  private final @Nullable String publicUrl;
  private final List<Duration> retryDelays;
  private final ScheduledExecutorService executor;

  @Autowired
  public IncidentNotifier(
      IncidentRepository incidents,
      AudienceRepository people,
      ChannelRepository channels,
      ChannelVault vault,
      ChannelSenders senders,
      PersonalMail mail,
      MeterRegistry meters,
      Clock clock,
      ArgosProperties properties,
      TestingHooks hooks) {
    this(
        incidents,
        people,
        channels,
        vault,
        senders,
        mail,
        meters,
        clock,
        properties.server() == null ? ZoneId.of("UTC") : properties.server().timezone(),
        properties.web() == null ? null : properties.web().publicUrl(),
        retryDelays(
            hooks.active().map(ArgosProperties.Testing::notifyRetryDelays).orElse(List.of())));
  }

  /** A notifier with explicit settings (tests). */
  public IncidentNotifier(
      IncidentRepository incidents,
      AudienceRepository people,
      ChannelRepository channels,
      ChannelVault vault,
      ChannelSenders senders,
      PersonalMail mail,
      MeterRegistry meters,
      Clock clock,
      ZoneId zone,
      @Nullable String publicUrl,
      List<Duration> retryDelays) {
    this.incidents = incidents;
    this.people = people;
    this.channels = channels;
    this.vault = vault;
    this.senders = senders;
    this.mail = mail;
    this.meters = meters;
    this.clock = clock;
    this.zone = zone;
    this.publicUrl = publicUrl;
    this.retryDelays = List.copyOf(retryDelays);
    ScheduledThreadPoolExecutor pool =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "argos-incident-notify");
              t.setDaemon(true);
              return t;
            });
    pool.setRemoveOnCancelPolicy(true);
    this.executor = pool;
  }

  /** The first two retry waits of the alert notifier (or the test build's override). */
  private static List<Duration> retryDelays(List<Duration> configured) {
    List<Duration> base =
        configured.size() >= 2
            ? configured
            : List.of(Duration.ofSeconds(5), Duration.ofSeconds(30));
    return List.copyOf(base.subList(0, 2));
  }

  @PreDestroy
  void stop() {
    executor.shutdownNow();
  }

  /**
   * Queues the notification of a change of {@code incidentId}; never blocks and never throws. The
   * incident is read again on the notifier thread, so the message shows the committed state.
   *
   * @param from the severity or status before the change, or null for a declaration
   */
  public void submit(UUID incidentId, Reason reason, @Nullable String from) {
    try {
      ScheduledFuture<?> unused =
          executor.schedule(() -> run(incidentId, reason, from), 0, TimeUnit.MILLISECONDS);
    } catch (RuntimeException e) {
      LOG.warn("The incident notification was not queued: {}", e.getClass().getSimpleName());
    }
  }

  /** What one notification is sent to. */
  record Plan(List<UUID> channelIds, Map<UUID, UUID> channelTeams, List<TeamMembers> members) {}

  /**
   * The members of one team that get an e-mail, checked against one application; {@code appId}
   * null: a team of the incident itself (ADR-0011 C-337), whose members see it through the team.
   */
  record TeamMembers(
      UUID teamId, @Nullable Integer appId, @Nullable String appName, List<UUID> userIds) {}

  /**
   * The targets of a notification: the picked channels, then the channels of every team that owns a
   * linked application or is a team of the incident (ADR-0011 C-337) and accepts this notification,
   * each channel once (its first team named), and the members of the teams with member e-mail.
   */
  static Plan plan(
      IncidentRow incident,
      Reason reason,
      List<TeamRow> teams,
      Map<Integer, AppRef> apps,
      IncidentRules.Severity severity) {
    List<UUID> channelIds = new ArrayList<>(incident.channelIds());
    Map<UUID, UUID> channelTeams = new LinkedHashMap<>();
    List<TeamMembers> members = new ArrayList<>();
    boolean resolution = reason == Reason.STATUS && "resolved".equals(incident.status());
    for (TeamRow team : teams) {
      if ("critical".equals(team.minSeverity()) && !severity.critical()) {
        continue;
      }
      if (resolution && !team.includeResolved()) {
        continue;
      }
      AppRef owned = null;
      for (Integer appId : incident.appIds()) {
        AppRef app = apps.get(appId);
        if (app == null) {
          continue;
        }
        if (team.appIds().contains(appId)
            || (app.group() != null && team.appGroups().contains(app.group()))) {
          owned = app;
          break;
        }
      }
      boolean incidentTeam = owned == null && incident.teamIds().contains(team.id());
      if (owned == null && !incidentTeam) {
        continue;
      }
      for (UUID channel : team.channels()) {
        if (!channelIds.contains(channel)) {
          channelIds.add(channel);
          channelTeams.put(channel, team.id());
        }
      }
      if (team.memberEmail() && !team.members().isEmpty()) {
        members.add(
            owned == null
                ? new TeamMembers(team.id(), null, null, team.members())
                : new TeamMembers(team.id(), owned.id(), owned.name(), team.members()));
      }
    }
    return new Plan(channelIds, channelTeams, members);
  }

  /**
   * The title of the message: {@code [INC-12] SEV2 declared: <title>}, {@code [INC-12] Severity
   * SEV1 (was SEV2): <title>}, {@code [INC-12] Stable (mitigated): <title>}, {@code [INC-12]
   * Resolved: <title>} or {@code [INC-12] Reopened: <title>}.
   */
  static String title(IncidentRow i, Reason reason, @Nullable String from) {
    String name = "[" + IncidentRules.name(i.number()) + "] ";
    String what =
        switch (reason) {
          case DECLARED -> i.severity() + " declared";
          case SEVERITY -> "Severity " + i.severity() + (from == null ? "" : " (was " + from + ")");
          case STATUS ->
              switch (i.status()) {
                case "stable" -> "Stable (mitigated)";
                case "resolved" -> "Resolved";
                default -> "resolved".equals(from) ? "Reopened" : "Active again";
              };
        };
    return name + what + ": " + i.title();
  }

  /** The body: incident fields only. */
  static String body(IncidentRow i, List<AppRef> apps, ZoneId zone, @Nullable String link) {
    IncidentRules.Severity severity = IncidentRules.Severity.parse("severity", i.severity());
    StringBuilder b = new StringBuilder();
    b.append(IncidentRules.name(i.number())).append(' ').append(i.title()).append('\n');
    b.append("Severity: ")
        .append(severity.name())
        .append(" (")
        .append(severity.meaningText())
        .append(")\n");
    b.append("Status: ").append(i.status()).append('\n');
    b.append("Commander: ").append(i.commanderName() == null ? "unassigned" : i.commanderName());
    b.append('\n');
    if (!apps.isEmpty()) {
      b.append("Applications: ");
      for (int n = 0; n < apps.size(); n++) {
        if (n > 0) {
          b.append(", ");
        }
        b.append(apps.get(n).name()).append(" (").append(apps.get(n).env()).append(')');
      }
      b.append('\n');
    }
    b.append("Started: ").append(PostmortemWriter.time(i.startedAt(), zone)).append('\n');
    if (i.resolvedAt() != null) {
      b.append("Resolved: ").append(PostmortemWriter.time(i.resolvedAt(), zone)).append('\n');
    }
    if (i.impact() != null && !i.impact().isBlank()) {
      b.append("Impact: ").append(i.impact().strip()).append('\n');
    }
    if (link != null) {
      b.append(link).append('\n');
    }
    return b.toString();
  }

  private void run(UUID incidentId, Reason reason, @Nullable String from) {
    try {
      Optional<IncidentRow> found = incidents.find(incidentId);
      if (found.isEmpty()) {
        return;
      }
      IncidentRow incident = found.get();
      IncidentRules.Severity severity =
          IncidentRules.Severity.parse("severity", incident.severity());
      Map<Integer, AppRef> apps = incidents.apps(incident.appIds());
      Plan plan = plan(incident, reason, people.teams(), apps, severity);
      String link = publicUrl == null ? null : publicUrl + "/incidents/" + incident.id();
      List<AppRef> named = new ArrayList<>(apps.values());
      String title = title(incident, reason, from);
      String text = body(incident, named, zone, link);
      Map<String, String> labels = new LinkedHashMap<>();
      labels.put("incident", IncidentRules.name(incident.number()));
      labels.put("incident_severity", incident.severity());
      labels.put("incident_status", incident.status());
      ChannelMessage message =
          new ChannelMessage(
              "incident",
              severity.critical() ? "critical" : "warn",
              null,
              null,
              null,
              title,
              text,
              List.of(),
              0,
              link,
              labels);
      List<PersonalMail.Mail> mails = mails(incident, plan, severity, title, text);
      int targets = plan.channelIds().size() + mails.size();
      if (targets == 0) {
        return;
      }
      Outcome outcome = new Outcome(incident.id(), reason, targets);
      for (UUID channel : plan.channelIds()) {
        deliver(new Delivery(channel, message, outcome, 1));
      }
      for (PersonalMail.Mail m : mails) {
        sendMail(m, message, outcome);
      }
    } catch (RuntimeException e) {
      LOG.warn(
          "The notification of incident {} failed: {}", incidentId, e.getClass().getSimpleName());
    }
  }

  private List<PersonalMail.Mail> mails(
      IncidentRow incident, Plan plan, IncidentRules.Severity severity, String title, String text) {
    if (plan.members().isEmpty()) {
      return List.of();
    }
    Instant now = clock.instant();
    List<PersonalMail.Mail> out = new ArrayList<>();
    Set<UUID> seen = new LinkedHashSet<>();
    for (TeamMembers t : plan.members()) {
      List<AlertNotification.UserTarget> users = new ArrayList<>();
      for (UUID user : t.userIds()) {
        if (seen.add(user)) {
          users.add(new AlertNotification.UserTarget(user, t.teamId()));
        }
      }
      if (users.isEmpty()) {
        continue;
      }
      AlertNotification.Severity s =
          severity.critical()
              ? AlertNotification.Severity.CRITICAL
              : AlertNotification.Severity.WARN;
      // The personal mail path checks each member's access to the application at the send (for a
      // team of the incident: its membership, ADR-0011 C-337) and applies the per-address limit;
      // the notification is a carrier for its recipients only.
      AlertNotification carrier =
          new AlertNotification(
              new AlertNotification.Group(t.appId(), t.appName(), null, s),
              AlertNotification.Kind.FIRING,
              List.of(
                  new AlertNotification.Item(
                      incident.id(),
                      new UUID(0, 0),
                      AlertNotification.Kind.FIRING,
                      s,
                      now,
                      Map.of(),
                      text)),
              0,
              title,
              text,
              AlertNotification.Recipients.of(List.of(), Map.of(), users),
              List.of());
      out.addAll(t.appId() == null ? mail.planTeamIncident(carrier, now) : mail.plan(carrier, now));
    }
    return out;
  }

  /** The counts of one notification, written to the timeline when every target is done. */
  private final class Outcome {
    private final UUID incidentId;
    private final Reason reason;
    private final AtomicInteger pending;
    private final AtomicInteger channelsSent = new AtomicInteger();
    private final AtomicInteger channelsFailed = new AtomicInteger();
    private final AtomicInteger mailsSent = new AtomicInteger();
    private final AtomicInteger mailsFailed = new AtomicInteger();
    private final Map<UUID, String> failures = new LinkedHashMap<>();

    Outcome(UUID incidentId, Reason reason, int targets) {
      this.incidentId = incidentId;
      this.reason = reason;
      this.pending = new AtomicInteger(targets);
    }

    void channel(UUID channel, @Nullable String error) {
      if (error == null) {
        channelsSent.incrementAndGet();
        counter("sent").increment();
      } else {
        channelsFailed.incrementAndGet();
        synchronized (failures) {
          failures.put(channel, error);
        }
        counter("failed").increment();
      }
      done();
    }

    void mail(boolean sent) {
      (sent ? mailsSent : mailsFailed).incrementAndGet();
      counter(sent ? "sent" : "failed").increment();
      done();
    }

    private void done() {
      if (pending.decrementAndGet() != 0) {
        return;
      }
      ObjectNode d = JSON.createObjectNode();
      d.put("reason", reason.wire());
      d.put("channels_sent", channelsSent.get());
      d.put("channels_failed", channelsFailed.get());
      d.put("emails_sent", mailsSent.get());
      d.put("emails_failed", mailsFailed.get());
      ArrayNode failed = d.putArray("failed_channels");
      synchronized (failures) {
        failures.forEach(
            (channel, error) ->
                failed.addObject().put("channel_id", channel.toString()).put("error", error));
      }
      try {
        incidents.addAutoRows(
            incidentId,
            List.of(
                new TimelineInsert(
                    UUID.randomUUID(),
                    clock.instant(),
                    "notification",
                    null,
                    JSON.writeValueAsString(d),
                    null)),
            IncidentRules.MAX_AUTO_ROWS);
      } catch (RuntimeException e) {
        LOG.warn(
            "The notification outcome of incident {} was not recorded: {}",
            incidentId,
            e.getClass().getSimpleName());
      }
    }
  }

  /** One channel delivery. */
  private record Delivery(UUID channelId, ChannelMessage message, Outcome outcome, int attempt) {}

  private void deliver(Delivery d) {
    String error;
    try {
      Instant now = clock.instant();
      Optional<ChannelRow> row = channels.find(d.channelId(), now);
      if (row.isEmpty() || !row.get().enabled()) {
        d.outcome().channel(d.channelId(), "channel_disabled");
        return;
      }
      try {
        NotificationChannel.OpenChannel open = vault.open(row.get(), now);
        senders.of(open.type()).send(open, d.message());
        d.outcome().channel(d.channelId(), null);
        return;
      } catch (DeliveryException e) {
        error = e.code();
      } catch (DestinationBlockedException e) {
        error = "destination_blocked";
      }
    } catch (RuntimeException e) {
      error = "internal_error";
    }
    if (d.attempt() <= retryDelays.size()) {
      Delivery next = new Delivery(d.channelId(), d.message(), d.outcome(), d.attempt() + 1);
      try {
        ScheduledFuture<?> unused =
            executor.schedule(
                () -> deliver(next),
                retryDelays.get(d.attempt() - 1).toMillis(),
                TimeUnit.MILLISECONDS);
        return;
      } catch (RuntimeException e) {
        // Shutting down: record the failure below.
      }
    }
    LOG.warn(
        "Incident notification to channel {} failed after {} attempts: {}",
        d.channelId(),
        d.attempt(),
        error);
    d.outcome().channel(d.channelId(), error == null ? "internal_error" : error);
  }

  private void sendMail(PersonalMail.Mail m, ChannelMessage message, Outcome outcome) {
    boolean sent = false;
    try {
      mail.send(m, message);
      sent = true;
    } catch (DeliveryException | RuntimeException e) {
      LOG.warn(
          "Incident notification e-mail to user {} failed: {}",
          m.userId(),
          e.getClass().getSimpleName());
    }
    outcome.mail(sent);
  }

  private Counter counter(String result) {
    return Counter.builder("argos.incident.notifications")
        .description("Incident notification deliveries by result (ADR-0010 C-285 (8))")
        .tag("result", result)
        .register(meters);
  }
}
