/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.teams;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.VisibleApps;
import io.argos.server.storage.postgres.auth.TeamRepository;
import io.argos.server.storage.postgres.auth.TeamRepository.Services;
import io.argos.server.storage.postgres.auth.TeamRepository.TeamRow;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * What every signed-in user sees of the teams (ADR-0010 C-284 (3)): the team list of the filters
 * ({@code GET /teams}) and the {@code team=<id>|mine} filter of the overview, the application list,
 * the alert history of every application and the report list. A team filter narrows the user's
 * visibility ({@link AppAccessPolicy}) to the team's services, it never widens it: the result is
 * the intersection, and a team's services are shown only as far as the caller may see them.
 */
@Component
public class TeamDirectory {

  /** The filter value of "the teams I belong to". */
  public static final String MINE = "mine";

  private static final Pattern UUID_TEXT =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  /**
   * A team as the filters list it.
   *
   * @param team the team and its counts
   * @param mine whether the caller belongs to it
   * @param appIds the applications of its services the caller sees (groups resolved now), sorted
   */
  public record Entry(TeamRow team, boolean mine, List<Integer> appIds) {}

  private final TeamRepository teams;
  private final AppAccessPolicy access;

  public TeamDirectory(TeamRepository teams, AppAccessPolicy access) {
    this.teams = teams;
    this.access = access;
  }

  /** Every team by name, with the caller's membership and the services it may see. */
  public List<Entry> list(ArgosPrincipal principal) {
    VisibleApps visible = access.visibility(principal);
    Set<UUID> mine = new TreeSet<>(teams.teamIdsOf(principal.userId()));
    Map<UUID, Services> services = teams.servicesByTeam();
    List<Entry> out = new ArrayList<>();
    for (TeamRow team : teams.list(TeamAdministration.MAX_TEAMS)) {
      Services s = services.getOrDefault(team.id(), Services.NONE);
      VisibleApps shown = access.visibility(s.asAccess()).intersect(visible);
      out.add(new Entry(team, mine.contains(team.id()), List.copyOf(shown.ids())));
    }
    return out;
  }

  /** The teams of a user, by name. */
  public List<UUID> teamsOf(UUID userId) {
    return teams.teamIdsOf(userId);
  }

  /**
   * The visibility of the current request's principal narrowed by a {@code team} filter.
   *
   * @see #visibility(ArgosPrincipal, String)
   */
  public VisibleApps visibility(@Nullable String team) {
    return visibility(ArgosPrincipal.current().orElse(null), team);
  }

  /**
   * The applications {@code principal} sees, narrowed by a {@code team} filter: absent or blank
   * keeps the visibility; {@value #MINE} keeps the services of the caller's teams (none when it
   * belongs to no team); a team id keeps that team's services.
   *
   * @throws ApiException 400 {@code filter_invalid} ({@code team: invalid_value} for anything but
   *     {@value #MINE} or a team id, {@code team: not_found} for a team that does not exist)
   */
  public VisibleApps visibility(@Nullable ArgosPrincipal principal, @Nullable String team) {
    VisibleApps base = access.visibility(principal);
    UUID teamId = parse(team);
    if (team == null || team.isBlank()) {
      return base;
    }
    if (principal == null) {
      return VisibleApps.only(Set.of());
    }
    List<UUID> ids;
    if (teamId == null) {
      ids = teams.teamIdsOf(principal.userId());
    } else {
      if (teams.existing(List.of(teamId)).isEmpty()) {
        throw new ApiException(ErrorCode.FILTER_INVALID, "The team does not exist")
            .detail("team", "not_found");
      }
      ids = List.of(teamId);
    }
    Services services = teams.servicesOf(ids);
    return base.intersect(access.visibility(services.asAccess()));
  }

  /**
   * The team id of a filter value; null for absent, blank or {@value #MINE}.
   *
   * @throws ApiException 400 {@code filter_invalid} ({@code team: invalid_value})
   */
  public static @Nullable UUID parse(@Nullable String team) {
    if (team == null || team.isBlank()) {
      return null;
    }
    String t = team.strip().toLowerCase(Locale.ROOT);
    if (MINE.equals(t)) {
      return null;
    }
    if (!UUID_TEXT.matcher(t).matches()) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("team", "invalid_value");
    }
    return UUID.fromString(t);
  }
}
