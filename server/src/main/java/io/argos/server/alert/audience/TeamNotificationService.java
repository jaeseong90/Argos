/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.audience;

import io.argos.server.alert.channel.PersonalMail;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.routing.Audiences;
import io.argos.server.alert.routing.EscalationStep;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.MemberCounts;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.TeamSettingsRow;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * A team's notification settings (ADR-0010 C-284 (5); 14 §4.14 {@code GET|PUT
 * /admin/teams/{teamId}/notifications}, administrators only): the channels (at most {@value
 * #MAX_CHANNELS}), member e-mail (default off), the minimum severity (default warn) and resolved
 * notices (default on). The alerts of the team's services reach it by these settings, and a
 * notification policy may name the team. Every change records {@code TEAM_NOTIFICATION_CHANGED}
 * with before and after and reloads the engine's routing.
 */
@Service
public class TeamNotificationService {

  /** Channels of a team at most. */
  public static final int MAX_CHANNELS = 10;

  private static final Logger LOG = LoggerFactory.getLogger(TeamNotificationService.class);

  private final AudienceRepository people;
  private final RoutingRepository routing;
  private final AlertEngine engine;
  private final PersonalMail mail;
  private final AuditService audit;
  private final Clock clock;

  public TeamNotificationService(
      AudienceRepository people,
      RoutingRepository routing,
      AlertEngine engine,
      PersonalMail mail,
      AuditService audit,
      Clock clock) {
    this.people = people;
    this.routing = routing;
    this.engine = engine;
    this.mail = mail;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * A team's settings as the API returns them.
   *
   * @param teamId the team
   * @param teamName its name
   * @param channels its channels in order
   * @param memberEmail whether members get an e-mail
   * @param minSeverity {@code warn} or {@code critical}
   * @param includeResolved whether RESOLVED notices are sent
   * @param updatedAt the last change, or null
   * @param updatedByName the user of the last change, or null
   * @param members the team's enabled members
   * @param membersWithEmail those of them with an address
   * @param smtpConfigured whether the server can send mail
   * @param escalation the team's escalation steps (at most 2, ADR-0010 C-285 (3))
   */
  public record View(
      UUID teamId,
      String teamName,
      List<UUID> channels,
      boolean memberEmail,
      String minSeverity,
      boolean includeResolved,
      Instant updatedAt,
      String updatedByName,
      int members,
      int membersWithEmail,
      boolean smtpConfigured,
      List<EscalationStep> escalation) {}

  /**
   * A change; a null field keeps its value.
   *
   * @param channels channel ids, at most {@value #MAX_CHANNELS}
   * @param memberEmail member e-mail on or off
   * @param minSeverity {@code warn} or {@code critical}
   * @param includeResolved resolved notices on or off
   * @param escalation the escalation steps as JSON (at most 2), or null: keep
   */
  public record Command(
      List<String> channels,
      Boolean memberEmail,
      String minSeverity,
      Boolean includeResolved,
      JsonNode escalation) {

    /** A change without escalation steps. */
    public Command(
        List<String> channels, Boolean memberEmail, String minSeverity, Boolean includeResolved) {
      this(channels, memberEmail, minSeverity, includeResolved, null);
    }
  }

  /** The settings of a team; 404 when the team does not exist. */
  public View get(UUID teamId) {
    return view(row(teamId));
  }

  /** Changes the settings of a team; 404 when it does not exist, 400 for an invalid field. */
  public View update(UUID teamId, Command command, Actor actor, UUID actorId) {
    TeamSettingsRow before = row(teamId);
    Command c = command == null ? new Command(null, null, null, null) : command;
    ApiException errors = null;
    List<UUID> channels = before.channels();
    if (c.channels() != null) {
      channels = new ArrayList<>();
      if (c.channels().size() > MAX_CHANNELS) {
        errors = invalid(errors).detail("channels", "too_many");
      } else {
        for (String s : c.channels()) {
          UUID id = uuid(s);
          if (id == null) {
            errors = invalid(errors).detail("channels", "invalid_channel_id");
            break;
          }
          if (!channels.contains(id)) {
            channels.add(id);
          }
        }
        if (errors == null
            && !channels.isEmpty()
            && routing.liveChannels(channels).size() != channels.size()) {
          errors = invalid(errors).detail("channels", "channel_not_found");
        }
      }
    }
    String minSeverity = before.minSeverity();
    if (c.minSeverity() != null) {
      if (!"warn".equals(c.minSeverity()) && !"critical".equals(c.minSeverity())) {
        errors = invalid(errors).detail("min_severity", "invalid");
      } else {
        minSeverity = c.minSeverity();
      }
    }
    if (errors != null) {
      throw errors;
    }
    List<EscalationStep> beforeSteps = Audiences.steps(people.teamEscalation(teamId));
    List<EscalationStep> steps = beforeSteps;
    if (c.escalation() != null) {
      steps = EscalationStep.parse(c.escalation(), "escalation", EscalationStep.MAX_TEAM_STEPS);
      checkSteps(steps);
    }
    boolean memberEmail = c.memberEmail() != null ? c.memberEmail() : before.memberEmail();
    boolean resolved = c.includeResolved() != null ? c.includeResolved() : before.includeResolved();
    Instant now = clock.instant();
    if (!people.saveTeamSettings(
        teamId, memberEmail, minSeverity, resolved, channels, actorId, now)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    if (c.escalation() != null
        && !people.saveTeamEscalation(
            teamId, EscalationStep.toJson(steps).toString(), actorId, now)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    TeamSettingsRow after = row(teamId);
    Map<String, Object> b = auditMap(before);
    b.put("escalation", escalationAudit(beforeSteps));
    Map<String, Object> a = auditMap(after);
    a.put("escalation", escalationAudit(steps));
    if (!b.equals(a)) {
      audit.record(
          AuditEvent.TEAM_NOTIFICATION_CHANGED,
          actor,
          Target.team(teamId, after.teamName()),
          AuditResult.success(),
          b,
          a);
    }
    try {
      engine.reloadAudience();
    } catch (IllegalStateException e) {
      // Not running (stopping): the next start loads the teams.
      LOG.debug("The alert audience was not reloaded: {}", e.getMessage());
    }
    return view(after);
  }

  private TeamSettingsRow row(UUID teamId) {
    if (teamId == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return people.teamSettings(teamId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private View view(TeamSettingsRow r) {
    MemberCounts counts = people.memberCounts(r.teamId());
    return new View(
        r.teamId(),
        r.teamName(),
        r.channels(),
        r.memberEmail(),
        r.minSeverity(),
        r.includeResolved(),
        r.updatedAt(),
        r.updatedByName(),
        counts.members(),
        counts.withEmail(),
        mail.smtpConfigured(),
        Audiences.steps(people.teamEscalation(r.teamId())));
  }

  /** Checks that the channels, teams and users of the steps exist. */
  private void checkSteps(List<EscalationStep> steps) {
    ApiException e = null;
    for (int i = 0; i < steps.size(); i++) {
      EscalationStep st = steps.get(i);
      String at = "escalation[" + i + "]";
      if (!st.channels().isEmpty()
          && routing.liveChannels(st.channels()).size() != st.channels().size()) {
        e = invalid(e).detail(at + ".channels", "channel_not_found");
      }
      if (!st.teams().isEmpty() && routing.liveTeams(st.teams()).size() != st.teams().size()) {
        e = invalid(e).detail(at + ".teams", "team_not_found");
      }
      if (!st.users().isEmpty() && routing.liveUsers(st.users()).size() != st.users().size()) {
        e = invalid(e).detail(at + ".users", "user_not_found");
      }
    }
    if (e != null) {
      throw e;
    }
  }

  /** The audited form of escalation steps (delays, flags and ids only). */
  private static List<Map<String, Object>> escalationAudit(List<EscalationStep> steps) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (EscalationStep st : steps) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("after_minutes", st.afterMinutes());
      m.put("include_warn", st.includeWarn());
      m.put("channels", st.channels().stream().map(UUID::toString).toList());
      m.put("teams", st.teams().stream().map(UUID::toString).toList());
      m.put("users", st.users().stream().map(UUID::toString).toList());
      out.add(m);
    }
    return out;
  }

  /** The audited fields (ids and flags only). */
  private static Map<String, Object> auditMap(TeamSettingsRow r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("channels", r.channels().stream().map(UUID::toString).toList());
    m.put("member_email", r.memberEmail());
    m.put("min_severity", r.minSeverity());
    m.put("include_resolved", r.includeResolved());
    return m;
  }

  private static ApiException invalid(ApiException e) {
    return e != null
        ? e
        : new ApiException(ErrorCode.INVALID_REQUEST, "The team notification settings are invalid");
  }

  private static UUID uuid(String s) {
    if (s == null) {
      return null;
    }
    try {
      UUID id = UUID.fromString(s);
      return Objects.equals(id.toString(), s.toLowerCase(java.util.Locale.ROOT)) ? id : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
