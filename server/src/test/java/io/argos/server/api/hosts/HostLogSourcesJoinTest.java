/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.hosts.HostLogSourcesController.LogSource;
import io.argos.server.api.hosts.HostLogSourcesController.Seen;
import io.argos.server.hostagent.settings.HostSettingsOptions;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The log sources of a host (ADR-0011 C-343 (5)): configured sources joined with seen files. */
class HostLogSourcesJoinTest {

  private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");

  @Test
  @DisplayName(
      "T-SV-782: each configured source gets the files its glob and source match: receiving with"
          + " lines in the last hour, silent with older lines only, not_seen without lines; files"
          + " no source names follow as unconfigured")
  void join() {
    List<HostSettingsOptions.ConfiguredSource> configured =
        HostSettingsOptions.sources(
            HostSettingsOptions.parse(
                    """
                    --log /opt/shop/logs/**/*.log=shop
                    --log /var/log/batch/*.log=batch
                    --nginx-access-log /var/log/nginx/access.log
                    --nginx-error-log /var/log/nginx/error.log
                    --journald""")
                .collection());
    List<Seen> seen =
        List.of(
            new Seen("shop", "/opt/shop/logs/a.log", NOW.minusSeconds(30), 10, 100),
            new Seen("shop", "/opt/shop/logs/2026/b.log", NOW.minusSeconds(7200), 0, 5),
            new Seen("batch", "/var/log/batch/x.log", NOW.minusSeconds(7200), 0, 3),
            new Seen("nginx", "/var/log/nginx/access.log", NOW.minusSeconds(5), 50, 900),
            new Seen("journald", "", NOW.minusSeconds(60), 4, 40),
            // Same file name, other source: not the shop source's file.
            new Seen("app", "/opt/shop/logs/c.log", NOW.minusSeconds(10), 1, 1),
            new Seen("file", "/srv/old.log", NOW.minusSeconds(4000), 0, 2));
    List<LogSource> out = HostLogSourcesController.join(configured, seen, NOW);
    assertThat(out)
        .extracting(LogSource::source, LogSource::option, LogSource::state)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("shop", "log", "receiving"),
            org.assertj.core.groups.Tuple.tuple("batch", "log", "silent"),
            org.assertj.core.groups.Tuple.tuple("nginx", "nginx_access_log", "receiving"),
            org.assertj.core.groups.Tuple.tuple("nginx_error", "nginx_error_log", "not_seen"),
            org.assertj.core.groups.Tuple.tuple("journald", "journald", "receiving"),
            org.assertj.core.groups.Tuple.tuple("app", "unconfigured", "receiving"),
            org.assertj.core.groups.Tuple.tuple("file", "unconfigured", "silent"));
    LogSource shop = out.get(0);
    assertThat(shop.files()).hasSize(2);
    assertThat(shop.lines1h()).isEqualTo(10);
    assertThat(shop.lines24h()).isEqualTo(105);
    assertThat(shop.lastLine()).isEqualTo(NOW.minusSeconds(30));
    assertThat(shop.pattern()).isEqualTo("/opt/shop/logs/**/*.log");
    LogSource error = out.get(3);
    assertThat(error.lastLine()).isNull();
    assertThat(error.files()).isEmpty();
    assertThat(out.get(5).pattern()).isNull();
    // Without remote settings every seen file is listed as unconfigured.
    assertThat(HostLogSourcesController.join(List.of(), seen, NOW))
        .hasSize(seen.size())
        .allSatisfy(s -> assertThat(s.option()).isEqualTo("unconfigured"));
  }
}
