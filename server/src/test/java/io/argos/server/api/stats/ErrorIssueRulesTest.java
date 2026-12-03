/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.stats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.stats.ErrorIssueRules.Effective;
import io.argos.server.api.stats.ErrorIssueRules.Filter;
import io.argos.server.api.stats.ErrorIssueRules.Status;
import io.argos.server.storage.postgres.errorissue.ErrorIssueRepository.StatusRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The error issue rules without storage (15 §9.7, ADR-0010 C-266): version order, regression on
 * read, the list filter and the input checks of {@code PUT .../status}.
 */
@Tag("req:F-U07")
class ErrorIssueRulesTest {

  private static final Instant CHANGED = Instant.parse("2026-12-01T10:00:00Z");
  private static final Instant BEFORE = CHANGED.minusSeconds(60);
  private static final Instant AFTER = CHANGED.plusSeconds(60);

  private static int order(String a, String b) {
    OptionalInt o = VersionOrder.compare(a, b, Map.of());
    assertThat(o).as("%s vs %s", a, b).isPresent();
    return Integer.signum(o.getAsInt());
  }

  private static List<String> versions(String... v) {
    return Arrays.asList(v);
  }

  @Test
  @DisplayName(
      "T-API-017a numeric versions order by their numbers, then by known qualifiers; build metadata"
          + " is ignored; unknown different qualifiers have no order")
  void numericOrder() {
    assertThat(order("1.4.2", "1.4.10")).isEqualTo(-1);
    assertThat(order("1.10", "1.9")).isEqualTo(1);
    assertThat(order("v2.0", "2.0.0")).isZero();
    assertThat(order("2.0.0", "1.99.99")).isEqualTo(1);
    assertThat(order("1.2.0-SNAPSHOT", "1.2.0")).isEqualTo(-1);
    assertThat(order("1.2.0-rc1", "1.2.0-rc2")).isEqualTo(-1);
    assertThat(order("1.2.0-beta", "1.2.0-rc1")).isEqualTo(-1);
    assertThat(order("1.2.0.RELEASE", "1.2.0")).isZero();
    assertThat(order("1.2.0-sp1", "1.2.0.Final")).isEqualTo(1);
    assertThat(order("1.2.0+build.7", "1.2.0+build.9")).isZero();
    assertThat(order("2026.12.01-a1b2c3", "2026.12.02-ffee00")).isEqualTo(-1);
    assertThat(order(" 1.0 ", "1.0")).isZero();
    assertThat(VersionOrder.compare("1.2.0-a1b2c3", "1.2.0-ffee00", Map.of())).isEmpty();
    assertThat(VersionOrder.compare("a1b2c3d", "1.0.0", Map.of())).isEmpty();
    assertThat(VersionOrder.isNumeric("v3")).isTrue();
    assertThat(VersionOrder.isNumeric("main-a1b2c3")).isFalse();
  }

  @Test
  @DisplayName(
      "T-API-017a versions without a numeric order follow the first time the application saw them"
          + " (dictionary app_version); unseen or equally seen versions have no order")
  void deployOrder() {
    Map<String, Instant> seen =
        Map.of(
            "a1b2c3d", Instant.parse("2026-11-01T00:00:00Z"),
            "ffee001", Instant.parse("2026-11-20T00:00:00Z"),
            "same-1", Instant.parse("2026-11-05T00:00:00Z"),
            "same-2", Instant.parse("2026-11-05T00:00:00Z"));
    assertThat(VersionOrder.compare("a1b2c3d", "ffee001", seen)).hasValue(-1);
    assertThat(VersionOrder.compare("ffee001", "a1b2c3d", seen)).hasValue(1);
    assertThat(VersionOrder.compare("1.2.0-a1", "1.2.0-b7x", Map.of())).isEmpty();
    assertThat(VersionOrder.compare("a1b2c3d", "never-seen", seen)).isEmpty();
    assertThat(VersionOrder.compare("same-1", "same-2", seen)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-API-017a a resolved group regresses when it occurs after the change; open and ignored"
          + " never do; without occurrences after the change it stays resolved")
  void regressionByTime() {
    assertThat(ErrorIssueRules.evaluate(Status.RESOLVED, null, CHANGED, AFTER, null, Map.of()))
        .isEqualTo(new Effective(Status.OPEN, true));
    assertThat(ErrorIssueRules.evaluate(Status.RESOLVED, null, CHANGED, BEFORE, null, Map.of()))
        .isEqualTo(new Effective(Status.RESOLVED, false));
    assertThat(ErrorIssueRules.evaluate(Status.RESOLVED, null, CHANGED, CHANGED, null, Map.of()))
        .as("an occurrence at the change itself is not after it")
        .isEqualTo(new Effective(Status.RESOLVED, false));
    assertThat(ErrorIssueRules.evaluate(Status.RESOLVED, null, CHANGED, null, null, Map.of()))
        .as("the clean-up deleted the group: nothing occurred")
        .isEqualTo(new Effective(Status.RESOLVED, false));
    assertThat(ErrorIssueRules.evaluate(Status.IGNORED, null, CHANGED, AFTER, null, Map.of()))
        .isEqualTo(new Effective(Status.IGNORED, false));
    assertThat(ErrorIssueRules.evaluate(Status.OPEN, null, CHANGED, AFTER, null, Map.of()))
        .isEqualTo(new Effective(Status.OPEN, false));
  }

  @Test
  @DisplayName(
      "T-API-017a with a resolved version only occurrences in that version or later regress;"
          + " older versions do not; a missing or unorderable version falls back to time")
  void regressionByVersion() {
    Map<String, Instant> none = Map.of();
    assertThat(evaluate("1.4.3", versions("1.4.2"), none).regressed()).isFalse();
    assertThat(evaluate("1.4.3", versions("1.4.2", "1.4.1"), none).status())
        .isEqualTo(Status.RESOLVED);
    assertThat(evaluate("1.4.3", versions("1.4.3"), none).regressed()).isTrue();
    assertThat(evaluate("1.4.3", versions("1.4.2", "1.5.0"), none).regressed()).isTrue();
    assertThat(evaluate("1.4.3", versions((String) null), none).regressed())
        .as("an occurrence without a reported version: time decides")
        .isTrue();
    assertThat(evaluate("1.4.3", versions("main-a1b2c3"), none).regressed())
        .as("no order determinable: time decides")
        .isTrue();
    assertThat(evaluate("1.4.3", List.of(), none).regressed())
        .as("last_seen moved but no ClickHouse row yet: time decides")
        .isTrue();
    Map<String, Instant> seen =
        Map.of(
            "old-sha", Instant.parse("2026-11-01T00:00:00Z"),
            "fix-sha", Instant.parse("2026-11-20T00:00:00Z"));
    assertThat(evaluate("fix-sha", versions("old-sha"), seen).regressed()).isFalse();
    assertThat(evaluate("fix-sha", versions("fix-sha"), seen).regressed()).isTrue();
    assertThat(evaluate("1.4.3", versions("1.4.2"), none).status()).isEqualTo(Status.RESOLVED);
  }

  private static Effective evaluate(
      String resolvedIn, List<String> since, Map<String, Instant> firstSeen) {
    return ErrorIssueRules.evaluate(
        Status.RESOLVED, resolvedIn, CHANGED, AFTER, new ArrayList<>(since), firstSeen);
  }

  @Test
  @DisplayName(
      "T-API-017a the status filter: default hides ignored, open includes regressed, regressed"
          + " alone, resolved excludes regressed, all; invalid values are refused")
  void filter() {
    assertThat(ErrorIssueRules.parseFilter(null)).isEqualTo(Set.of(Filter.OPEN, Filter.RESOLVED));
    assertThat(ErrorIssueRules.parseFilter(" ")).isEqualTo(ErrorIssueRules.DEFAULT_FILTER);
    assertThat(ErrorIssueRules.parseFilter("all")).isEqualTo(ErrorIssueRules.ALL);
    assertThat(ErrorIssueRules.parseFilter("open, ignored"))
        .isEqualTo(Set.of(Filter.OPEN, Filter.IGNORED));
    assertThat(ErrorIssueRules.parseFilter("open,closed")).isNull();
    assertThat(ErrorIssueRules.parseFilter("open,")).isNull();

    Effective open = Effective.OPEN;
    Effective regressed = new Effective(Status.OPEN, true);
    Effective resolved = new Effective(Status.RESOLVED, false);
    Effective ignored = new Effective(Status.IGNORED, false);
    Set<Filter> def = ErrorIssueRules.DEFAULT_FILTER;
    assertThat(List.of(open, regressed, resolved, ignored))
        .extracting(e -> e.selectedBy(def))
        .containsExactly(true, true, true, false);
    assertThat(List.of(open, regressed, resolved, ignored))
        .extracting(e -> e.selectedBy(Set.of(Filter.OPEN)))
        .containsExactly(true, true, false, false);
    assertThat(List.of(open, regressed, resolved, ignored))
        .extracting(e -> e.selectedBy(Set.of(Filter.REGRESSED)))
        .containsExactly(false, true, false, false);
    assertThat(List.of(open, regressed, resolved, ignored))
        .extracting(e -> e.selectedBy(Set.of(Filter.RESOLVED)))
        .containsExactly(false, false, true, false);
  }

  @Test
  @DisplayName(
      "T-API-017a the filter becomes a keep list (no open groups asked) or a leave-out list of the"
          + " stored statuses")
  void selection() {
    ErrorIssueService.Index index =
        new ErrorIssueService.Index(
            Map.of(
                1L, entry(1, "open", Effective.OPEN),
                2L, entry(2, "resolved", new Effective(Status.OPEN, true)),
                3L, entry(3, "resolved", new Effective(Status.RESOLVED, false)),
                4L, entry(4, "ignored", new Effective(Status.IGNORED, false))));
    ErrorIssueService.Selection def = index.select(ErrorIssueRules.DEFAULT_FILTER);
    assertThat(def.only()).isFalse();
    assertThat(def.groups()).containsExactly(4L);
    ErrorIssueService.Selection open = index.select(Set.of(Filter.OPEN));
    assertThat(open.only()).isFalse();
    assertThat(open.groups()).containsExactlyInAnyOrder(3L, 4L);
    ErrorIssueService.Selection regressed = index.select(Set.of(Filter.REGRESSED));
    assertThat(regressed.only()).isTrue();
    assertThat(regressed.groups()).containsExactly(2L);
    ErrorIssueService.Selection mixed = index.select(Set.of(Filter.RESOLVED, Filter.IGNORED));
    assertThat(mixed.only()).isTrue();
    assertThat(mixed.groups()).containsExactlyInAnyOrder(3L, 4L);
    assertThat(index.select(ErrorIssueRules.ALL).none()).isTrue();
    assertThat(index.effective(99L)).isEqualTo(Effective.OPEN);
  }

  private static ErrorIssueService.Entry entry(long group, String status, Effective effective) {
    return new ErrorIssueService.Entry(
        new StatusRow(group, status, null, null, null, null, CHANGED, AFTER), effective);
  }

  @Test
  @DisplayName(
      "T-API-017c PUT .../status input: status required and closed, resolved_in_version only with"
          + " resolved (1 to 128 characters, no control characters), note at most 500 characters"
          + " with line breaks")
  void inputs() {
    assertThat(ErrorIssueService.parseStatus(" resolved ")).isEqualTo(Status.RESOLVED);
    assertDetail(() -> ErrorIssueService.parseStatus(null), "status", "required");
    assertDetail(() -> ErrorIssueService.parseStatus("closed"), "status", "invalid");
    assertDetail(() -> ErrorIssueService.parseStatus("RESOLVED"), "status", "invalid");

    assertThat(ErrorIssueService.version(Status.RESOLVED, " 1.4.3 ")).isEqualTo("1.4.3");
    assertThat(ErrorIssueService.version(Status.RESOLVED, "  ")).isNull();
    assertThat(ErrorIssueService.version(Status.IGNORED, null)).isNull();
    assertDetail(
        () -> ErrorIssueService.version(Status.IGNORED, "1.0"),
        "resolved_in_version",
        "not_allowed");
    assertDetail(
        () -> ErrorIssueService.version(Status.RESOLVED, "x".repeat(129)),
        "resolved_in_version",
        "too_long");
    assertThat(ErrorIssueService.version(Status.RESOLVED, "x".repeat(128))).hasSize(128);
    assertDetail(
        () -> ErrorIssueService.version(Status.RESOLVED, "1.0\n2"),
        "resolved_in_version",
        "control_character");

    assertThat(ErrorIssueService.note("line one\nline two\ttab")).contains("\n");
    assertThat(ErrorIssueService.note("   ")).isNull();
    assertThat(ErrorIssueService.note("n".repeat(500))).hasSize(500);
    assertDetail(() -> ErrorIssueService.note("n".repeat(501)), "note", "too_long");
    assertDetail(() -> ErrorIssueService.note("bell\u0007"), "note", "control_character");
  }

  private static void assertDetail(Runnable call, String field, String reason) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            ApiException.class,
            e ->
                assertThat(e.details())
                    .as("%s %s", field, reason)
                    .anySatisfy(
                        d -> {
                          assertThat(d.field()).isEqualTo(field);
                          assertThat(d.reason()).isEqualTo(reason);
                        }));
  }
}
