/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.incident.IncidentChanges.Change;
import io.argos.server.incident.IncidentTimeline.Entry;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.LinkedAlertRow;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The postmortem of an incident (ADR-0010 C-285 (8)): the draft that the postmortem button puts
 * into the editor, built from the incident's fields, a summary of its timeline, its linked alerts
 * and the changes before it, and the Markdown document of {@code GET
 * /incidents/{id}/postmortem.md}.
 *
 * <p>Only server-made sentences, operator text (titles, notes, the incident's texts, rule names)
 * and names (applications, instances, versions) go into it: event titles and details, command
 * results and any other collected text never do (SEC-39). Pure functions.
 */
public final class PostmortemWriter {

  /** Timeline lines of a draft at most (the rest is summarised as a count). */
  static final int MAX_TIMELINE_LINES = 100;

  /** Linked alert lines at most. */
  static final int MAX_ALERT_LINES = 50;

  /** Change lines at most. */
  static final int MAX_CHANGE_LINES = 30;

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx", Locale.ROOT);

  private PostmortemWriter() {}

  /**
   * Everything the writer reads.
   *
   * @param incident the incident with its texts
   * @param apps the linked applications the caller may see
   * @param restrictedApps linked applications the caller may not see
   * @param timeline the merged timeline the caller may see
   * @param alerts the linked alerts the caller may see
   * @param changes the changes before the start
   * @param appNames names of the applications the caller may see
   * @param zone the server's display time zone
   * @param now the current time
   */
  public record Input(
      IncidentRow incident,
      List<AppRef> apps,
      int restrictedApps,
      List<Entry> timeline,
      List<LinkedAlertRow> alerts,
      List<Change> changes,
      Map<Integer, String> appNames,
      ZoneId zone,
      Instant now) {}

  /** The draft for the postmortem editor (plain text with Markdown headings). */
  public static String draft(Input in) {
    IncidentRow i = in.incident();
    StringBuilder out = new StringBuilder();
    out.append("## Summary\n\n");
    out.append(orPlaceholder(i.summary(), "What happened, in two or three sentences."))
        .append("\n\n");
    out.append("## Impact\n\n");
    out.append(orPlaceholder(i.impact(), "Who was affected, and how.")).append('\n');
    if (i.customerImpactStart() != null || i.customerImpactEnd() != null) {
      out.append("\nCustomer impact: ")
          .append(time(i.customerImpactStart(), in.zone()))
          .append(" to ")
          .append(time(i.customerImpactEnd(), in.zone()))
          .append('\n');
    }
    out.append("\n## Timeline\n\n");
    timeline(out, in);
    out.append("\n## Root cause\n\n");
    out.append(orPlaceholder(i.rootCause(), "Why it happened.")).append("\n\n");
    out.append("## What changed before the start\n\n");
    changes(out, in);
    out.append("\n## Linked alerts\n\n");
    alerts(out, in);
    out.append("\n## Resolution and recovery\n\n");
    out.append("How the impact was mitigated and the service recovered.\n\n");
    out.append("## Action items\n\n");
    out.append("- [ ] \n");
    return out.toString();
  }

  /** The Markdown document of the incident (download). */
  public static String markdown(Input in) {
    IncidentRow i = in.incident();
    StringBuilder out = new StringBuilder();
    out.append("# ")
        .append(IncidentRules.name(i.number()))
        .append(": ")
        .append(inline(i.title()))
        .append("\n\n");
    IncidentRules.Severity severity = IncidentRules.Severity.parse("severity", i.severity());
    out.append("| Field | Value |\n|---|---|\n");
    row(out, "Severity", severity.name() + " (" + severity.meaningText() + ")");
    row(out, "Status", i.status());
    row(out, "Commander", i.commanderName() == null ? "unassigned" : i.commanderName());
    row(out, "Applications", apps(in));
    row(out, "Started", time(i.startedAt(), in.zone()));
    if (i.stableAt() != null) {
      row(out, "Stable", time(i.stableAt(), in.zone()));
    }
    if (i.resolvedAt() != null) {
      row(out, "Resolved", time(i.resolvedAt(), in.zone()));
      row(out, "Duration", duration(Duration.between(i.startedAt(), i.resolvedAt())));
    }
    if (i.customerImpactStart() != null || i.customerImpactEnd() != null) {
      row(
          out,
          "Customer impact",
          time(i.customerImpactStart(), in.zone())
              + " to "
              + time(i.customerImpactEnd(), in.zone()));
    }
    row(out, "Declared by", i.declaredByName() == null ? "Argos (automatic)" : i.declaredByName());
    row(out, "Exported", time(in.now(), in.zone()));
    out.append('\n');
    section(out, "Impact", i.impact());
    section(out, "Summary", i.summary());
    section(out, "Root cause", i.rootCause());
    if (i.postmortem() != null && !i.postmortem().isBlank()) {
      out.append("## Postmortem\n\n").append(block(i.postmortem())).append("\n\n");
    } else {
      out.append("## Postmortem (draft)\n\n").append(block(draft(in))).append('\n');
    }
    out.append("## Timeline\n\n");
    timeline(out, in);
    out.append("\n## Linked alerts\n\n");
    alerts(out, in);
    out.append("\n## What changed before the start\n\n");
    changes(out, in);
    return escapeMarkup(out.toString());
  }

  private static void timeline(StringBuilder out, Input in) {
    int written = 0;
    int skipped = 0;
    for (Entry e : in.timeline()) {
      String line = line(e, in);
      if (line == null) {
        continue;
      }
      if (written >= MAX_TIMELINE_LINES) {
        skipped++;
        continue;
      }
      out.append("- ").append(time(e.ts(), in.zone())).append(' ').append(line).append('\n');
      written++;
    }
    if (written == 0) {
      out.append("- (no entries)\n");
    }
    if (skipped > 0) {
      out.append("- ... and ").append(skipped).append(" more entries\n");
    }
  }

  /** The summary line of a timeline entry, or null for entries the summary leaves out. */
  static @Nullable String line(Entry e, Input in) {
    String who = e.actor() == null ? "" : " by " + inline(e.actor());
    return switch (e.type()) {
      case "note" -> "Note" + who + ": " + inline(firstLine(e.text()));
      case "incident" ->
          switch (e.kind()) {
            case "declared" -> "Declared " + e.detail().getOrDefault("severity", "") + who;
            case "status" -> "Status " + e.detail().getOrDefault("to", "") + who;
            case "severity" -> "Severity " + e.detail().getOrDefault("to", "") + who;
            case "commander" ->
                "Commander "
                    + inline(
                        e.detail()
                            .getOrDefault("to_name", e.detail().containsKey("to") ? "changed" : ""))
                    + who;
            case "alert_attached" -> "Alert linked" + who;
            case "alert_detached" -> "Alert unlinked" + who;
            default -> null;
          };
      case "alert" ->
          "Alert \""
              + inline(e.ruleName() == null ? "rule" : e.ruleName())
              + "\" "
              + (e.toState() == null ? "" : e.toState())
              + (e.severity() == null ? "" : " (" + e.severity() + ")")
              + appSuffix(e.appId(), in);
      case "event" -> eventLine(e, in);
      case "command" ->
          "Command "
              + e.kind()
              + (e.instanceName() == null ? "" : " to " + inline(e.instanceName()))
              + (e.status() == null ? "" : " (" + e.status() + ")")
              + who;
      case "evidence" ->
          "Captured "
              + e.kind()
              + (e.instanceName() == null ? "" : " of " + inline(e.instanceName()))
              + (e.detail().containsKey("skip_reason")
                  ? " (skipped: " + e.detail().get("skip_reason") + ")"
                  : "");
      default -> null;
    };
  }

  private static @Nullable String eventLine(Entry e, Input in) {
    String app = appSuffix(e.appId(), in);
    String instance = e.instanceName() == null ? "" : " (" + inline(e.instanceName()) + ")";
    return switch (e.kind()) {
      case "deploy" ->
          "Deploy" + (e.version() == null ? "" : " of version " + inline(e.version())) + app;
      case "config" -> "Configuration change" + app;
      case "kill_switch" -> "Kill switch" + app;
      case "crash" -> "JVM crash" + app + instance;
      case "state" -> "Instance " + e.detail().getOrDefault("to", "state change") + app + instance;
      case "start" ->
          e.instanceId() == null ? "Argos server started" : "Agent start" + app + instance;
      case "stop" ->
          e.instanceId() == null ? "Argos server stopped" : "Agent stop" + app + instance;
      case "maintenance" -> "Maintenance window" + app;
      case "retention_emergency" -> "Emergency retention drop (Argos storage)";
      default -> null;
    };
  }

  private static void alerts(StringBuilder out, Input in) {
    if (in.alerts().isEmpty()) {
      out.append("- (none)\n");
      return;
    }
    int n = 0;
    for (LinkedAlertRow a : in.alerts()) {
      if (n++ >= MAX_ALERT_LINES) {
        out.append("- ... and ").append(in.alerts().size() - MAX_ALERT_LINES).append(" more\n");
        break;
      }
      out.append("- \"")
          .append(inline(a.ruleName() == null ? "rule" : a.ruleName()))
          .append("\"")
          .append(a.severity() == null ? "" : " (" + a.severity() + ")")
          .append(appSuffix(a.appId(), in))
          .append(", fired ")
          .append(time(a.eventTs(), in.zone()));
      if (a.currentState() != null) {
        out.append(", now ").append(a.currentState());
      }
      if (a.auto()) {
        out.append(" (linked automatically)");
      }
      out.append('\n');
    }
  }

  private static void changes(StringBuilder out, Input in) {
    if (in.changes().isEmpty()) {
      out.append("- (no deployment, configuration, restart or infrastructure change found)\n");
      return;
    }
    int n = 0;
    for (Change c : in.changes()) {
      if (n++ >= MAX_CHANGE_LINES) {
        out.append("- ... and ").append(in.changes().size() - MAX_CHANGE_LINES).append(" more\n");
        break;
      }
      out.append("- ")
          .append(time(c.ts(), in.zone()))
          .append(" (")
          .append(duration(Duration.ofSeconds(c.secondsBefore())))
          .append(" before) ")
          .append(changeText(c, in))
          .append('\n');
    }
  }

  static String changeText(Change c, Input in) {
    String app = appSuffix(c.appId(), in);
    String instance = c.instanceName() == null ? "" : " (" + inline(c.instanceName()) + ")";
    String who = c.actor() == null ? "" : " by " + inline(c.actor());
    return switch (c.kind()) {
      case "deploy" ->
          "Deploy" + (c.version() == null ? "" : " of version " + inline(c.version())) + app + who;
      case "config" -> "Configuration change" + app + who;
      case "kill_switch" -> "Kill switch" + app + who;
      case "agent_restart" -> "Agent restart" + app + instance;
      case "instance_down" -> "Instance DOWN" + app + instance;
      case "retention_emergency" -> "Emergency retention drop (Argos storage)";
      case "disk" ->
          "Disk alert \""
              + inline(c.ruleName() == null ? "rule" : c.ruleName())
              + "\" firing"
              + app
              + instance;
      default -> c.kind();
    };
  }

  private static String appSuffix(@Nullable Integer appId, Input in) {
    if (appId == null) {
      return "";
    }
    String name = in.appNames().get(appId);
    return name == null ? "" : " on " + inline(name);
  }

  private static String apps(Input in) {
    StringBuilder s = new StringBuilder();
    for (AppRef a : in.apps()) {
      if (s.length() > 0) {
        s.append(", ");
      }
      s.append(inline(a.name())).append(" (").append(inline(a.env())).append(')');
    }
    if (in.restrictedApps() > 0) {
      if (s.length() > 0) {
        s.append(", ");
      }
      s.append(in.restrictedApps()).append(" restricted");
    }
    return s.length() == 0 ? "none" : s.toString();
  }

  private static void section(StringBuilder out, String heading, @Nullable String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    out.append("## ").append(heading).append("\n\n").append(block(text)).append("\n\n");
  }

  private static void row(StringBuilder out, String field, String value) {
    out.append("| ").append(field).append(" | ").append(cell(value)).append(" |\n");
  }

  private static String orPlaceholder(@Nullable String text, String placeholder) {
    return text == null || text.isBlank() ? placeholder : text.strip();
  }

  private static String firstLine(@Nullable String text) {
    if (text == null) {
      return "";
    }
    String t = text.strip();
    int nl = t.indexOf('\n');
    String first = nl < 0 ? t : t.substring(0, nl).strip() + " ...";
    return first.length() > 300 ? first.substring(0, 300) + " ..." : first;
  }

  /** A time in the display zone, or "unknown". */
  static String time(@Nullable Instant t, ZoneId zone) {
    return t == null ? "unknown" : TIME.format(t.atZone(zone));
  }

  /** A duration as "1d 2h 3m" (minutes at least: "0m"). */
  static String duration(Duration d) {
    long minutes = Math.max(0, d.toMinutes());
    long days = minutes / 1440;
    long hours = (minutes % 1440) / 60;
    long mins = minutes % 60;
    StringBuilder s = new StringBuilder();
    if (days > 0) {
      s.append(days).append("d ");
    }
    if (days > 0 || hours > 0) {
      s.append(hours).append("h ");
    }
    s.append(mins).append('m');
    return s.toString();
  }

  /** Text for a single line: line breaks become spaces. */
  static String inline(@Nullable String text) {
    if (text == null) {
      return "";
    }
    return text.replace('\r', ' ').replace('\n', ' ');
  }

  /** A table cell: as {@link #inline}, with the column separator escaped. */
  private static String cell(String text) {
    return inline(text).replace("|", "\\|");
  }

  /** A multi-line block: line breaks kept. */
  static String block(String text) {
    return text.strip().replace("\r\n", "\n");
  }

  /**
   * Escapes the angle brackets of a whole Markdown document (its own structure has none), so that a
   * Markdown renderer never sees markup that operator text or a name did not mean.
   */
  static String escapeMarkup(String markdown) {
    return markdown.replace("<", "&lt;").replace(">", "&gt;");
  }
}
