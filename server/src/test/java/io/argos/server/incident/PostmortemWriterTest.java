/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.incident.IncidentChanges.Change;
import io.argos.server.incident.IncidentTimeline.Entry;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.LinkedAlertRow;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-093a {@link PostmortemWriter} (ADR-0010 C-285 (8)): the draft fills its sections from the
 * incident's fields, a timeline summary, the linked alerts and the changes; the Markdown document
 * has the field table and escapes angle brackets; event titles and other collected text never get
 * in (SEC-39).
 */
@Tag("req:SEC-39")
class PostmortemWriterTest {

  private static final Instant START = Instant.parse("2026-12-06T01:00:00Z");
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

  private static IncidentRow incident(String postmortem) {
    return new IncidentRow(
        UUID.randomUUID(),
        12,
        "Checkout <down>",
        "SEV2",
        "resolved",
        UUID.randomUUID(),
        "alice",
        UUID.randomUUID(),
        "alice",
        "alert",
        null,
        START,
        START.plus(Duration.ofMinutes(20)),
        START.plus(Duration.ofMinutes(80)),
        "Payments failed for 30% of users",
        START,
        START.plus(Duration.ofMinutes(40)),
        START,
        START,
        null,
        List.of(3),
        List.of(),
        1,
        1,
        "Pool exhausted after a deploy",
        "Connection leak in 1.4.0",
        postmortem);
  }

  private static PostmortemWriter.Input input(String postmortem, List<Entry> timeline) {
    LinkedAlertRow alert =
        new LinkedAlertRow(
            UUID.randomUUID(),
            START,
            UUID.randomUUID(),
            "Pool usage high",
            3,
            "prod",
            "app",
            null,
            null,
            "critical",
            true,
            START,
            null,
            "RESOLVED",
            START.plus(Duration.ofMinutes(70)));
    Change deploy =
        new Change(
            UUID.randomUUID().toString(),
            START.minus(Duration.ofMinutes(12)),
            "deploy",
            3,
            null,
            null,
            "1.4.0",
            "ci",
            null,
            null,
            720);
    return new PostmortemWriter.Input(
        incident(postmortem),
        List.of(new AppRef(3, "shop", "prod", null, false)),
        1,
        timeline,
        List.of(alert),
        List.of(deploy),
        Map.of(3, "shop"),
        SEOUL,
        START.plus(Duration.ofHours(3)));
  }

  private static Entry entry(String type, String kind, String text, Map<String, String> detail) {
    return new Entry(
        UUID.randomUUID().toString(),
        START.plus(Duration.ofMinutes(5)),
        type,
        kind,
        text,
        null,
        "bob",
        3,
        12,
        "shop-12",
        null,
        "Pool usage high",
        "critical",
        "PENDING",
        "FIRING",
        null,
        null,
        "DONE",
        "EVENT TITLE MUST NOT APPEAR",
        "1.4.0",
        detail);
  }

  @Test
  @DisplayName(
      "T-SV-093a the draft has its sections filled from fields, timeline, alerts and changes, and"
          + " no event title")
  void draft() {
    String draft =
        PostmortemWriter.draft(
            input(
                null,
                List.of(
                    entry("incident", "declared", null, Map.of("severity", "SEV2")),
                    entry("alert", "firing", null, Map.of()),
                    entry("event", "deploy", null, Map.of()),
                    entry("event", "crash", null, Map.of()),
                    entry("note", "note", "Rolled back\nsecond line", Map.of()),
                    entry("command", "thread_dump", null, Map.of()))));
    assertThat(draft)
        .contains("## Summary\n\nPool exhausted after a deploy")
        .contains("## Impact\n\nPayments failed for 30% of users")
        .contains("Customer impact: 2026-12-06 10:00 +09:00 to 2026-12-06 10:40 +09:00")
        .contains("## Root cause\n\nConnection leak in 1.4.0")
        .contains("Declared SEV2 by bob")
        .contains("Alert \"Pool usage high\" FIRING (critical) on shop")
        .contains("Deploy of version 1.4.0 on shop")
        .contains("JVM crash on shop (shop-12)")
        .contains("Note by bob: Rolled back ...")
        .contains("Command thread_dump to shop-12 (DONE) by bob")
        .contains("(12m before) Deploy of version 1.4.0 on shop by ci")
        .contains(
            "\"Pool usage high\" (critical) on shop, fired 2026-12-06 10:00 +09:00, now RESOLVED")
        .contains("## Action items")
        .doesNotContain("EVENT TITLE MUST NOT APPEAR");
  }

  @Test
  @DisplayName(
      "T-SV-093b the Markdown document: field table, texts, the postmortem or its draft, angle"
          + " brackets escaped")
  void markdown() {
    String md = PostmortemWriter.markdown(input("Our <b>own</b> postmortem", List.of()));
    assertThat(md)
        .startsWith("# INC-12: Checkout &lt;down&gt;\n")
        .contains("| Severity | SEV2 (major function down) |")
        .contains("| Status | resolved |")
        .contains("| Commander | alice |")
        .contains("| Applications | shop (prod), 1 restricted |")
        .contains("| Started | 2026-12-06 10:00 +09:00 |")
        .contains("| Duration | 1h 20m |")
        .contains("## Postmortem\n\nOur &lt;b&gt;own&lt;/b&gt; postmortem")
        .contains("## Root cause")
        .doesNotContain("<b>")
        .doesNotContain("Postmortem (draft)");
    String withDraft = PostmortemWriter.markdown(input("  ", List.of()));
    assertThat(withDraft).contains("## Postmortem (draft)").contains("- (no entries)");
  }

  @Test
  @DisplayName("T-SV-093c the timeline summary keeps 100 lines and counts the rest")
  void timelineCap() {
    List<Entry> many = new ArrayList<>();
    for (int i = 0; i < PostmortemWriter.MAX_TIMELINE_LINES + 5; i++) {
      many.add(entry("note", "note", "n" + i, Map.of()));
    }
    String draft = PostmortemWriter.draft(input(null, many));
    assertThat(draft).contains("- ... and 5 more entries");
    assertThat(PostmortemWriter.duration(Duration.ofMinutes(1_563))).isEqualTo("1d 2h 3m");
    assertThat(PostmortemWriter.duration(Duration.ofSeconds(30))).isEqualTo("0m");
  }
}
