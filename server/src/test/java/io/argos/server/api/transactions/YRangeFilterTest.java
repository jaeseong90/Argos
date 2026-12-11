/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.transactions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.CursorCodec;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.xlog.YRange;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.config.ArgosProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The Y-axis rectangle shared by {@code GET .../xlog/groups}, {@code POST .../xlog/summary} and the
 * {@code POST .../transactions/search} filters (ADR-0011 C-331 (6), 14 §4.5·§4.6): {@link YRange}
 * validation, and the search plan's query parameters, applied-filter names and cursor scope. The
 * statements themselves run against ClickHouse in {@code LiveConsoleIT} (T-API-376, T-API-377).
 */
@Tag("req:C-331")
class YRangeFilterTest {

  private static final int APP = 7;
  private static final String FROM = "2026-12-11T09:00:00Z";
  private static final String TO = "2026-12-11T10:00:00Z";

  private final ArgosProperties properties = AuthTestProperties.defaults();
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-11T10:30:00Z"), ZoneOffset.UTC);
  private final TransactionSearchService service =
      new TransactionSearchService(
          null, null, null, new CursorCodec(), new QuerySources(properties, clock), properties);

  @Test
  @DisplayName(
      "T-API-375 y, y_min and y_max: elapsed_ms by default with 0 to 2^32 - 1, the six depth"
          + " columns case-insensitive; another column 400 y/unsupported_value, a negative or too"
          + " large bound 400 out_of_range, y_max below y_min 400 below_y_min")
  void parse() {
    assertThat(YRange.parse(null, null, null)).isEqualTo(YRange.NONE);
    assertThat(YRange.NONE).isEqualTo(new YRange("elapsed_ms", 0, 0xFFFF_FFFFL));
    assertThat(YRange.parse(" ", null, null)).isEqualTo(YRange.NONE);
    assertThat(YRange.parse("CPU_time_ms", 5L, 9L)).isEqualTo(new YRange("cpu_time_ms", 5, 9));
    for (String column :
        new String[] {
          "sql_time_ms", "ext_time_ms", "cpu_time_ms", "dbc_wait_ms", "sql_count", "ext_count"
        }) {
      assertThat(YRange.parse(column, null, null).column()).isEqualTo(column);
    }
    assertThat(YRange.given(null, null, null)).isFalse();
    assertThat(YRange.given("", null, null)).isFalse();
    assertThat(YRange.given(null, 0L, null)).isTrue();
    assertThat(YRange.given("sql_count", null, null)).isTrue();

    assertRefused(() -> YRange.parse("http_status", null, null), "y", "unsupported_value");
    assertRefused(() -> YRange.parse("elapsed_ms; DROP", null, null), "y", "unsupported_value");
    assertRefused(() -> YRange.parse("cpu_time_ms", -1L, null), "y_min", "out_of_range");
    assertRefused(() -> YRange.parse(null, null, -1L), "y_max", "out_of_range");
    assertRefused(() -> YRange.parse(null, null, 0x1_0000_0000L), "y_max", "out_of_range");
    assertRefused(() -> YRange.parse("sql_count", 5L, 4L), "y_max", "below_y_min");
  }

  @Test
  @DisplayName(
      "T-SV-548 transaction search: the plan bounds y (default elapsed_ms 0..2^32 - 1, which is no"
          + " bound), names y among the applied filters only when given, and a cursor of one"
          + " rectangle does not continue another")
  void searchPlan() {
    TransactionSearchService.Plan plain = service.plan(APP, request(filters(null, null, null)), 50);
    Map<String, Object> p = plain.params().asMap();
    assertThat(p).containsEntry("y", "elapsed_ms");
    assertThat(String.valueOf(p.get("y_min"))).isEqualTo("0");
    assertThat(String.valueOf(p.get("y_max"))).isEqualTo("4294967295");
    assertThat(plain.filterNames()).doesNotContain("y");

    TransactionSearchService.Plan rect =
        service.plan(APP, request(filters("sql_time_ms", 100L, 400L)), 50);
    Map<String, Object> q = rect.params().asMap();
    assertThat(q).containsEntry("y", "sql_time_ms");
    assertThat(String.valueOf(q.get("y_min"))).isEqualTo("100");
    assertThat(String.valueOf(q.get("y_max"))).isEqualTo("400");
    assertThat(rect.filterNames()).contains("y");
    assertThat(rect.scope()).isNotEqualTo(plain.scope());
    assertThat(service.plan(APP, request(filters("sql_time_ms", 100L, 401L)), 50).scope())
        .isNotEqualTo(rect.scope());
    assertThat(service.plan(APP, request(filters("SQL_TIME_MS", 100L, 400L)), 50).scope())
        .isEqualTo(rect.scope());

    assertRefused(
        () -> service.plan(APP, request(filters("cpu_time_ms", -1L, null)), 50),
        "y_min",
        "out_of_range");
    assertRefused(
        () -> service.plan(APP, request(filters("thread", null, null)), 50),
        "y",
        "unsupported_value");
  }

  private static TransactionSearch.Filters filters(String y, Long yMin, Long yMax) {
    return new TransactionSearch.Filters(
        null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
        null, y, yMin, yMax);
  }

  private static TransactionSearch.Request request(TransactionSearch.Filters filters) {
    return new TransactionSearch.Request(FROM, TO, null, filters, null, null, 10);
  }

  private static void assertRefused(Runnable call, String field, String reason) {
    ApiException e = catchThrowableOfType(ApiException.class, call::run);
    assertThat(e).as(field + " " + reason).isNotNull();
    // As on GET .../xlog/groups: an unknown column is a request error, a bound a filter error.
    assertThat(e.errorCode())
        .isEqualTo(field.equals("y") ? ErrorCode.INVALID_REQUEST : ErrorCode.FILTER_INVALID);
    assertThat(e.details()).containsExactly(new ErrorBody.Detail(field, reason));
  }
}
