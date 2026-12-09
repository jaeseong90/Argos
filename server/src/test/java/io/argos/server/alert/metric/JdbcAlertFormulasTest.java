/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.metric.CounterFormulas.SeriesStats;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-361a~c (ADR-0011 C-310, 12 §5.14.1): the JDBC alert metrics of one instance computed from
 * the agent's series {@code jdbc_resource_issues_total{pool, kind}} (counter: the window increase)
 * and {@code jdbc_connections_held_long{pool}} (gauge: the largest pool).
 */
@Tag("req:C-310")
class JdbcAlertFormulasTest {

  private static final long WINDOW_S = 300;

  private static String issues(String pool, String kind) {
    return "jdbc_resource_issues_total{pool=\"" + pool + "\",kind=\"" + kind + "\"}";
  }

  private static SeriesStats counter(double increase) {
    return new SeriesStats(0, 3, increase);
  }

  private static SeriesStats gauge(double avg) {
    return new SeriesStats(avg * 2, 2, 0);
  }

  private static final Map<String, SeriesStats> SERIES =
      Map.of(
          issues("HikariPool-1", "connection_not_closed"),
          counter(2),
          issues("HikariPool-2", "connection_not_closed"),
          counter(1),
          issues("HikariPool-1", "connection_held_long"),
          counter(4),
          issues("HikariPool-1", "statement_not_closed"),
          counter(5),
          issues("HikariPool-1", "resultset_not_closed"),
          counter(6),
          issues("HikariPool-1", "commit_missing"),
          counter(7),
          issues("HikariPool-1", "fetch_excess"),
          counter(8),
          "jdbc_connections_held_long{pool=\"HikariPool-1\"}",
          gauge(3),
          "jdbc_connections_held_long{pool=\"HikariPool-2\"}",
          gauge(1),
          "jvm_threads_live",
          gauge(40));

  @Test
  @DisplayName(
      "T-SV-361a jdbc_connection_leaks = increase of connection_not_closed + connection_held_long"
          + " over every pool")
  void connectionLeaks() {
    assertThat(CounterFormulas.value(AlertMetric.JDBC_CONNECTION_LEAKS, SERIES, WINDOW_S))
        .isEqualTo(2 + 1 + 4.0);
  }

  @Test
  @DisplayName(
      "T-SV-361b jdbc_statement_leaks = statement_not_closed + resultset_not_closed; commit and"
          + " fetch on their own")
  void statementLeaks() {
    assertThat(CounterFormulas.value(AlertMetric.JDBC_STATEMENT_LEAKS, SERIES, WINDOW_S))
        .isEqualTo(5 + 6.0);
    assertThat(CounterFormulas.value(AlertMetric.JDBC_COMMIT_MISSING, SERIES, WINDOW_S))
        .isEqualTo(7.0);
    assertThat(CounterFormulas.value(AlertMetric.JDBC_FETCH_EXCESS, SERIES, WINDOW_S))
        .isEqualTo(8.0);
    assertThat(CounterFormulas.value(AlertMetric.JDBC_CONNECTIONS_HELD_LONG, SERIES, WINDOW_S))
        .isEqualTo(3.0);
  }

  @Test
  @DisplayName(
      "T-SV-361c an instance that sends metrics but had no issue reads 0, an instance without"
          + " series reads no data; the series are kept by the alert rings")
  void instanceWithoutIssues() {
    Map<String, SeriesStats> quiet = Map.of("jvm_threads_live", gauge(40));
    assertThat(CounterFormulas.value(AlertMetric.JDBC_CONNECTION_LEAKS, quiet, WINDOW_S))
        .isEqualTo(0.0);
    assertThat(CounterFormulas.value(AlertMetric.JDBC_CONNECTIONS_HELD_LONG, quiet, WINDOW_S))
        .isEqualTo(0.0);
    assertThat(CounterFormulas.value(AlertMetric.JDBC_STATEMENT_LEAKS, Map.of(), WINDOW_S))
        .isNull();
    assertThat(CounterFormulas.kept(issues("HikariPool-1", "fetch_excess"))).isTrue();
    assertThat(CounterFormulas.kept("jdbc_connections_held_long{pool=\"p\"}")).isTrue();
  }
}
