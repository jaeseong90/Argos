/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.logs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.auth.VisibleApps;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Request rules of the log API (14 §4.20, ADR-0010 C-280 (7)). */
@Tag("req:F-S13")
class LogsServiceTest {

  @Test
  @DisplayName("T-API-022a search text: ClickHouse tokens, at most 8, punctuation separates")
  void tokens() {
    assertThat(LogsService.tokens("Order 42 failed: timeout!"))
        .containsExactly("Order", "42", "failed", "timeout");
    assertThat(LogsService.tokens("a.b-c/d e_f 주문"))
        .containsExactly("a", "b", "c", "d", "e_f", "주문");
    assertThat(LogsService.tokens("x x x")).containsExactly("x");
    assertThat(LogsService.tokens("1 2 3 4 5 6 7 8 9 10")).hasSize(LogsService.MAX_TOKENS);
    assertThat(LogsService.tokens("*** ...")).isEmpty();
  }

  @Test
  @DisplayName("T-API-022a levels, match mode and histogram step")
  void rules() {
    assertThat(LogsService.levels(null)).isEqualTo(LogsService.LEVELS);
    assertThat(LogsService.levels(List.of("error", "WARN"))).containsExactly("ERROR", "WARN");
    assertThatThrownBy(() -> LogsService.levels(List.of("DEBUG"))).isInstanceOf(ApiException.class);
    assertThat(LogsService.match(null)).isFalse();
    assertThat(LogsService.match("token")).isFalse();
    assertThat(LogsService.match("substring")).isTrue();
    assertThatThrownBy(() -> LogsService.match("regex")).isInstanceOf(ApiException.class);
    assertThat(LogsService.step(Duration.ofMinutes(10))).isEqualTo(10);
    assertThat(LogsService.step(Duration.ofHours(1))).isEqualTo(60);
    assertThat(LogsService.step(Duration.ofHours(24))).isEqualTo(1800);
  }

  private static LogSearch.Filters scopeFilters(List<Integer> apps, List<String> hosts) {
    return new LogSearch.Filters(
        null, null, null, null, null, null, null, null, null, apps, hosts, null);
  }

  @Test
  @DisplayName(
      "T-SV-765: the /logs scope (ADR-0011 C-340): no app_id or host_entity_id filter reads every"
          + " visible application and host; a filter reads the named ones the caller may see only"
          + " (an invisible value selects nothing, never everything); a caller who sees everything"
          + " is not narrowed")
  void scope() {
    LogsService.Visible restricted =
        new LogsService.Visible(VisibleApps.only(Set.of(1, 2)), false, Set.of(10L, 11L));
    LogsService.Scope all = LogsService.scope(restricted, LogSearch.Filters.none());
    assertThat(all.appsAll()).isFalse();
    assertThat(all.apps()).containsExactlyInAnyOrder(1, 2);
    assertThat(all.hostsAll()).isFalse();
    assertThat(all.hosts()).containsExactlyInAnyOrder(10L, 11L);

    LogsService.Scope hostOnly = LogsService.scope(restricted, scopeFilters(null, List.of("10")));
    assertThat(hostOnly.apps()).isEmpty();
    assertThat(hostOnly.appsAll()).isFalse();
    assertThat(hostOnly.hosts()).containsExactly(10L);

    LogsService.Scope invisible =
        LogsService.scope(restricted, scopeFilters(List.of(3), List.of("12")));
    assertThat(invisible.appsAll()).isFalse();
    assertThat(invisible.apps()).isEmpty();
    assertThat(invisible.hostsAll()).isFalse();
    assertThat(invisible.hosts()).isEmpty();

    LogsService.Visible admin = new LogsService.Visible(VisibleApps.ALL, true, Set.of());
    assertThat(LogsService.scope(admin, LogSearch.Filters.none()).appsAll()).isTrue();
    assertThat(LogsService.scope(admin, LogSearch.Filters.none()).hostsAll()).isTrue();
    LogsService.Scope named =
        LogsService.scope(admin, scopeFilters(List.of(7), List.of("18446744073709551615")));
    assertThat(named.apps()).containsExactly(7);
    assertThat(named.hosts()).containsExactly(-1L);
    assertThat(named.hostsAll()).isFalse();

    assertThatThrownBy(() -> LogsService.scope(admin, scopeFilters(List.of(0), null)))
        .isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> LogsService.scope(admin, scopeFilters(null, List.of("x1"))))
        .isInstanceOf(ApiException.class);
  }

  @Test
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-847: a host_entity_id filter also reads the Java lines of the instances that run on"
          + " the host (runs_on, ADR-0011 C-345 (6)), of the applications the caller may see only;"
          + " a host the caller may not see brings none; without a filter nothing is added")
  void hostInstances() {
    Map<Long, Map<Integer, Integer>> on =
        Map.of(
            10L, Map.of(501, 1, 502, 3),
            12L, Map.of(503, 1));
    LogsService.Visible restricted =
        new LogsService.Visible(
            VisibleApps.only(Set.of(1, 2)),
            false,
            Set.of(10L, 11L),
            h -> on.getOrDefault(h, Map.of()));
    LogsService.Scope host = LogsService.scope(restricted, scopeFilters(null, List.of("10")));
    assertThat(host.hosts()).containsExactly(10L);
    assertThat(host.apps()).as("no application asked for").isEmpty();
    assertThat(host.hostInstances())
        .as("instance 502 belongs to application 3, which the caller may not see")
        .containsExactly(501);
    assertThat(LogsService.scope(restricted, scopeFilters(null, List.of("12"))).hostInstances())
        .as("host 12 is not visible: it selects nothing")
        .isEmpty();
    assertThat(LogsService.scope(restricted, LogSearch.Filters.none()).hostInstances()).isEmpty();
    LogsService.Scope both = LogsService.scope(restricted, scopeFilters(List.of(2), List.of("10")));
    assertThat(both.apps()).containsExactly(2);
    assertThat(both.hostInstances()).containsExactly(501);

    LogsService.Visible admin =
        new LogsService.Visible(VisibleApps.ALL, true, Set.of(), h -> on.get(10L));
    assertThat(LogsService.scope(admin, scopeFilters(null, List.of("10"))).hostInstances())
        .containsExactlyInAnyOrder(501, 502);
    // the scope is part of the cursor digest: another host's instances are another scope
    assertThat(host.toString()).contains("[501]");
  }

  @Test
  @DisplayName(
      "T-SV-765a: source names are validated (lower case, at most 32 characters, 20 values)")
  void sources() {
    assertThat(LogsService.sources(null)).isEmpty();
    assertThat(LogsService.sources(List.of("nginx", " journald ", "nginx")))
        .containsExactly("nginx", "journald");
    assertThatThrownBy(() -> LogsService.sources(List.of("Nginx")))
        .isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> LogsService.sources(List.of("a".repeat(33))))
        .isInstanceOf(ApiException.class);
  }
}
