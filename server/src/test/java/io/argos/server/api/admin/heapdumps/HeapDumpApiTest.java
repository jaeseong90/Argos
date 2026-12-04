/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.heapdumps;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.admin.command.CommandKind;
import io.argos.server.auth.Role;
import io.argos.server.storage.postgres.heapdump.HeapDumpRepository.HeapDumpRow;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The heap dump API's representations (ADR-0010 C-282 (3), 14 §4.10): the progress is shown only
 * while uploading and stays within [0, 1]; the command is administrator-only with a 30-minute
 * server cooldown; the download name carries no path or markup from the instance name.
 */
@Tag("req:F-A39")
@Tag("req:SEC-94")
class HeapDumpApiTest {

  private static HeapDumpRow row(String status, Long source, Long received, String instance) {
    return new HeapDumpRow(
        UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-000000000001"),
        3,
        7,
        instance,
        null,
        null,
        status,
        null,
        source,
        received,
        null,
        null,
        null,
        null,
        Instant.parse("2026-12-04T10:00:00Z"),
        null,
        Instant.parse("2026-12-04T10:00:09Z"),
        null,
        null);
  }

  @Test
  @DisplayName(
      "T-API-025a progress = received source bytes / source bytes while uploading only, clamped"
          + " to [0, 1]; null in every other state or without a size")
  void progress() {
    assertThat(HeapDumpDtos.HeapDumpView.of(row("uploading", 1000L, 250L, "a")).progress())
        .isEqualTo(0.25);
    assertThat(HeapDumpDtos.HeapDumpView.of(row("uploading", 1000L, 5000L, "a")).progress())
        .isEqualTo(1.0);
    assertThat(HeapDumpDtos.HeapDumpView.of(row("uploading", 0L, 0L, "a")).progress()).isNull();
    assertThat(HeapDumpDtos.HeapDumpView.of(row("available", 1000L, 1000L, "a")).progress())
        .isNull();
    assertThat(HeapDumpDtos.HeapDumpView.of(row("dumping", null, null, "a")).progress()).isNull();
  }

  @Test
  @DisplayName(
      "T-API-025b heap_dump is an administrator command with a 30-minute server cooldown and no"
          + " sensitive-view result")
  void command() {
    assertThat(CommandKind.of("heap_dump")).contains(CommandKind.HEAP_DUMP);
    assertThat(CommandKind.HEAP_DUMP.role()).isEqualTo(Role.ADMIN);
    assertThat(CommandKind.HEAP_DUMP.cooldown()).isEqualTo(Duration.ofMinutes(30));
    assertThat(CommandKind.HEAP_DUMP.proto().getNumber()).isEqualTo(13);
  }

  @Test
  @DisplayName(
      "T-API-025c the download name: heapdump-<instance>-<UTC time>Z.hprof.gz with the instance"
          + " name reduced to [A-Za-z0-9._-] and at most 64 characters")
  void downloadName() {
    assertThat(
            io.argos.server.artifacts.HeapDumpService.downloadName(
                row("available", 1L, 1L, "shop:8080")))
        .isEqualTo("heapdump-shop_8080-20261204-100009Z.hprof.gz");
    String evil =
        io.argos.server.artifacts.HeapDumpService.downloadName(
            row("available", 1L, 1L, "../\"<x>\r\n" + "a".repeat(100)));
    assertThat(evil).matches("heapdump-[A-Za-z0-9._-]{1,64}-20261204-100009Z\\.hprof\\.gz");
    assertThat(evil).doesNotContain("/").doesNotContain("\"").doesNotContain("<");
    assertThat(
            io.argos.server.artifacts.HeapDumpService.downloadName(row("available", 1L, 1L, null)))
        .startsWith("heapdump-instance-7-");
  }
}
