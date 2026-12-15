/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static io.argos.server.testing.hostagent.HostPipelineRequests.topProcess;
import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.hostagent.HostProcessRow;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.resource.v1.Resource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The host agent's top processes (docs/27 section 3.3.12, ADR-0011 C-343 (1)). */
@Tag("req:C-343")
@Tag("req:SEC-143")
class TopProcessesTest {

  private static final Instant AT = Instant.parse("2026-12-14T08:00:00.250Z");
  private static final Instant NOW = AT.plusSeconds(2);

  private static ResourceMetrics withLimit(ResourceMetrics r, int limit) {
    return r.toBuilder()
        .setResource(
            Resource.newBuilder(r.getResource())
                .addAttributes(attr(TopProcesses.LIMIT_ATTRIBUTE, Integer.toString(limit))))
        .build();
  }

  @Test
  @DisplayName(
      "T-SV-802: a process is named by process.executable.name, else the base name of the first"
          + " word of process.command; the pid, command line, path and owner are never stored;"
          + " control characters are dropped and names cut at 128; a process without a name is"
          + " counted, not stored")
  void names() {
    List<KeyValue> a = new ArrayList<>();
    a.add(attr("process.executable.name", "nginx"));
    a.add(attr("process.command", "/usr/sbin/other"));
    assertThat(TopProcesses.name(a)).isEqualTo("nginx");
    assertThat(TopProcesses.name(List.of(attr("process.command", "/opt/app/bin/worker --id 7"))))
        .isEqualTo("worker");
    assertThat(TopProcesses.name(List.of(attr("process.command", "postgres: checkpointer"))))
        .isEqualTo("postgres:");
    assertThat(TopProcesses.name(List.of(attr("process.executable.name", "a\u0007b\nc"))))
        .isEqualTo("abc");
    assertThat(TopProcesses.name(List.of(attr("process.executable.name", "x".repeat(300)))))
        .hasSize(TopProcesses.MAX_NAME_CHARS);
    assertThat(TopProcesses.name(List.of(attr("process.executable.name", " \u0001 ")))).isNull();
    assertThat(TopProcesses.name(List.of(attr("process.pid", 7)))).isNull();

    TopProcesses.Result r =
        TopProcesses.convert(
            9,
            List.of(
                topProcess(
                    "web-1",
                    AT,
                    4242,
                    "java",
                    "java -Dpassword=argos-seed-secret -jar app.jar",
                    0.5,
                    0.25,
                    1_000),
                topProcess("web-1", AT, 77, null, "", 0.1, 0, 5)),
            NOW);
    assertThat(r.unnamed()).isEqualTo(1);
    assertThat(r.rows()).hasSize(1);
    HostProcessRow row = r.rows().get(0);
    assertThat(row.name()).isEqualTo("java");
    assertThat(row.entityId()).isEqualTo(9);
    assertThat(row.ts()).isEqualTo(Instant.parse("2026-12-14T08:00:00Z"));
    assertThat(row.toString())
        .doesNotContain("4242")
        .doesNotContain("argos-seed-secret")
        .doesNotContain("/usr/local/bin")
        .doesNotContain("argos-seed-owner");
  }

  @Test
  @DisplayName(
      "T-SV-803: the processes of one name are added up (count, CPU percent over states, RSS);"
          + " of a scrape the union of the top n by CPU and the top n by memory is kept"
          + " (argos.top.limit 1 to 50, default 20); two scrapes in one report stay apart")
  void topByCpuAndMemory() {
    List<ResourceMetrics> scrape = new ArrayList<>();
    // two worker processes: 2 x (30 % + 10 %) = 80 %, 2 x 100 MB
    scrape.add(topProcess("web-1", AT, 1, "worker", "worker", 0.3, 0.1, 100_000_000));
    scrape.add(topProcess("web-1", AT, 2, "worker", "worker", 0.3, 0.1, 100_000_000));
    // CPU-heavy, little memory
    scrape.add(topProcess("web-1", AT, 3, "burner", "burner", 1.5, 0.0, 1_000));
    // memory-heavy, idle
    scrape.add(topProcess("web-1", AT, 4, "cache", "cache", 0.0, 0.0, 900_000_000));
    // neither
    scrape.add(topProcess("web-1", AT, 5, "sleepy", "sleepy", 0.0, 0.0, 10));
    TopProcesses.Result all = TopProcesses.convert(1, scrape, NOW);
    assertThat(all.rows()).extracting(HostProcessRow::name).hasSize(4);
    HostProcessRow worker =
        all.rows().stream().filter(x -> x.name().equals("worker")).findFirst().orElseThrow();
    assertThat(worker.processes()).isEqualTo(2);
    assertThat(worker.cpuPercent()).isCloseTo(80.0, within(1e-9));
    assertThat(worker.rssBytes()).isEqualTo(200_000_000L);

    List<ResourceMetrics> limited = new ArrayList<>(scrape);
    limited.set(0, withLimit(limited.get(0), 1));
    TopProcesses.Result one = TopProcesses.convert(1, limited, NOW);
    // top 1 by CPU: burner (150 %); top 1 by memory: cache
    assertThat(one.rows()).extracting(HostProcessRow::name).containsExactly("burner", "cache");

    // an invalid limit keeps the default
    List<ResourceMetrics> invalid = new ArrayList<>(scrape);
    invalid.set(0, withLimit(invalid.get(0), 51));
    assertThat(TopProcesses.convert(1, invalid, NOW).rows()).hasSize(4);
    assertThat(TopProcesses.limit("0", 20)).isEqualTo(20);
    assertThat(TopProcesses.limit("50", 20)).isEqualTo(50);
    assertThat(TopProcesses.limit("x", 7)).isEqualTo(7);

    // 30 names by CPU and 30 others by memory, default 20: 20 + 20 rows
    List<ResourceMetrics> many = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      many.add(topProcess("web-1", AT, 100 + i, "cpu" + i, "c", 0.01 * (i + 1), 0, 1));
      many.add(topProcess("web-1", AT, 200 + i, "mem" + i, "m", 0, 0, 1_000_000L * (i + 1)));
    }
    List<HostProcessRow> rows = TopProcesses.convert(1, many, NOW).rows();
    assertThat(rows).hasSize(40);
    assertThat(rows).extracting(HostProcessRow::name).contains("cpu29", "cpu10", "mem29", "mem10");
    assertThat(rows).extracting(HostProcessRow::name).doesNotContain("cpu9", "mem9");

    // a second scrape in the same report gives its own rows
    List<ResourceMetrics> two = new ArrayList<>(scrape);
    two.add(topProcess("web-1", AT.plusSeconds(30), 1, "worker", "worker", 0.1, 0, 1));
    TopProcesses.Result r = TopProcesses.convert(1, two, AT.plusSeconds(31));
    assertThat(r.rows()).filteredOn(x -> x.name().equals("worker")).hasSize(2);
  }
}
