/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.teams;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.users.Emails;
import io.argos.server.storage.postgres.auth.TeamRepository.Services;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The input rules of teams and user e-mail addresses (ADR-0010 C-284 (1), (3), (4)) without a
 * database: team names, descriptions and services, the {@code team} filter value, the e-mail form
 * check, the intersection of a team filter with a user's visibility and the fail-closed answers of
 * {@link AppAccessPolicy#canUserSeeApp}.
 */
@Tag("req:SEC-95")
class TeamRulesTest {

  private static String detail(Runnable r) {
    try {
      r.run();
    } catch (ApiException e) {
      return e.errorCode().code() + " " + e.details();
    }
    throw new AssertionError("no ApiException");
  }

  @Test
  @DisplayName(
      "T-SV-070i team names are stripped, 1 to 64 characters without control characters;"
          + " descriptions at most 256, empty is none")
  void namesAndDescriptions() {
    assertThat(TeamAdministration.name("  Payments  ")).isEqualTo("Payments");
    assertThat(TeamAdministration.name("결제팀")).isEqualTo("결제팀");
    assertThat(TeamAdministration.name("x".repeat(64))).hasSize(64);
    assertThat(detail(() -> TeamAdministration.name("   "))).contains("required");
    assertThat(detail(() -> TeamAdministration.name(null))).contains("required");
    assertThat(detail(() -> TeamAdministration.name("x".repeat(65)))).contains("invalid");
    assertThat(detail(() -> TeamAdministration.name("a\u0007b"))).contains("invalid");
    assertThat(TeamAdministration.description("   ")).isNull();
    assertThat(TeamAdministration.description(null)).isNull();
    assertThat(TeamAdministration.description(" d ")).isEqualTo("d");
    assertThat(detail(() -> TeamAdministration.description("d".repeat(257)))).contains("invalid");
    assertThat(detail(() -> TeamAdministration.description("line\nbreak"))).contains("invalid");
  }

  @Test
  @DisplayName(
      "T-SV-070i team services: positive application ids and 1 to 64 character group names,"
          + " duplicates dropped, at most 200")
  void services() {
    Services s =
        TeamAdministration.services(List.of(3, 1, 3), Arrays.asList(" shop ", "shop", "pay"));
    assertThat(s.sortedAppIds()).containsExactly(1, 3);
    assertThat(s.sortedGroups()).containsExactly("pay", "shop");
    assertThat(TeamAdministration.services(null, null)).isEqualTo(Services.NONE);
    assertThat(detail(() -> TeamAdministration.services(List.of(0), List.of()))).contains("apps");
    assertThat(detail(() -> TeamAdministration.services(Arrays.asList(1, null), List.of())))
        .contains("apps");
    assertThat(detail(() -> TeamAdministration.services(List.of(), List.of("g".repeat(65)))))
        .contains("groups");
    List<Integer> many = IntStream.rangeClosed(1, 201).boxed().toList();
    assertThat(detail(() -> TeamAdministration.services(many, List.of())))
        .startsWith("limit_exceeded")
        .contains("too_many");
  }

  @Test
  @DisplayName(
      "T-SV-070i the team filter value: absent, blank and mine name no team id, a lower- or"
          + " upper-case UUID is a team, anything else 400 filter_invalid")
  void filterValue() {
    UUID id = UUID.randomUUID();
    assertThat(TeamDirectory.parse(null)).isNull();
    assertThat(TeamDirectory.parse("  ")).isNull();
    assertThat(TeamDirectory.parse("mine")).isNull();
    assertThat(TeamDirectory.parse("MINE")).isNull();
    assertThat(TeamDirectory.parse(id.toString())).isEqualTo(id);
    assertThat(TeamDirectory.parse(id.toString().toUpperCase(Locale.ROOT))).isEqualTo(id);
    assertThat(detail(() -> TeamDirectory.parse("everyone")))
        .startsWith("filter_invalid")
        .contains("team");
    assertThat(detail(() -> TeamDirectory.parse(id + "x"))).startsWith("filter_invalid");
  }

  @Test
  @DisplayName(
      "T-SV-070i e-mail addresses: form only, at most 254 characters and a 64 character local"
          + " part; blank clears; the value is never in the error")
  void emails() {
    assertThat(Emails.normalize(" ops@example.com ", "email")).isEqualTo("ops@example.com");
    assertThat(Emails.normalize("first.last+tag@mail.example.co.kr", "email"))
        .isEqualTo("first.last+tag@mail.example.co.kr");
    assertThat(Emails.normalize("", "email")).isNull();
    assertThat(Emails.normalize(null, "email")).isNull();
    for (String bad :
        List.of(
            "plain",
            "@example.com",
            "a@b",
            "a b@example.com",
            "a@@example.com",
            "a@example..com",
            "a@-example.com",
            "<a>@example.com",
            "a".repeat(65) + "@example.com",
            "a@" + "b".repeat(250) + ".com")) {
      String message = detail(() -> Emails.normalize(bad, "email"));
      assertThat(message).as(bad).contains("email").doesNotContain(bad);
    }
  }

  @Test
  @DisplayName(
      "T-SV-070i a team filter narrows a visibility, never widens it: all ∩ team = team, listed"
          + " ∩ team = the common ids")
  void intersection() {
    VisibleApps team = VisibleApps.only(Set.of(1, 2, 3));
    assertThat(VisibleApps.ALL.intersect(team)).isEqualTo(team);
    assertThat(team.intersect(VisibleApps.ALL)).isEqualTo(team);
    assertThat(VisibleApps.only(Set.of(2, 3, 4)).intersect(team).ids()).containsExactly(2, 3);
    assertThat(VisibleApps.only(Set.of(9)).intersect(team).none()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-070i canUserSeeApp fails closed without a repository, a user or a positive app id")
  void canUserSeeAppFailsClosed() {
    AppAccessPolicy policy = new AppAccessPolicy();
    assertThat(policy.canUserSeeApp(UUID.randomUUID(), 1)).isFalse();
    assertThat(policy.canUserSeeApp(null, 1)).isFalse();
    assertThat(policy.canUserSeeApp(UUID.randomUUID(), 0)).isFalse();
  }

  @Test
  @DisplayName("T-SV-070i ApiException keeps its code for the checks above")
  void exceptionShape() {
    assertThatThrownBy(() -> TeamAdministration.name("")).isInstanceOf(ApiException.class);
  }
}
