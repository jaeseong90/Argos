/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.report.ReportFormat.Change;
import io.argos.server.report.ReportFormat.Good;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What a scheduled report sends (ADR-0010 C-275 (4)), from its stored snapshot:
 *
 * <ul>
 *   <li>e-mail: a subject, a plain text body and an HTML alternative ({@link #mailHtml}). Every
 *       value of the HTML is escaped, collected strings are cut to {@value #MAIL_TEXT_MAX}
 *       characters, styles are inline and there is no image, stylesheet, script or other external
 *       reference (no phone-home, O-P01); the only link is the report page on this server ({@code
 *       argos.web.public-url}), left out when that is not set;
 *   <li>Slack: a few summary lines and the link ({@link #slackJson});
 *   <li>webhook: {@code {schema_version: 1, report: {id, kind, app, env, period, kpis}, link}}
 *       ({@link #webhookJson}), signed and validated like an alert notification.
 * </ul>
 *
 * Messages are English, like the alert notifications.
 */
public final class ReportMessages {

  /** Most characters of a collected string in a message. */
  public static final int MAIL_TEXT_MAX = 120;

  /** Rows of each top list in a message. */
  static final int ROWS = ReportBody.TOP;

  /** Deploy markers listed in a message. */
  static final int DEPLOYS = 5;

  /** The webhook payload version. */
  public static final int SCHEMA_VERSION = 1;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final DateTimeFormatter LOCAL_MINUTE =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

  private static final String TEXT = "#1f2328";
  private static final String MUTED = "#6b7280";
  private static final String BORDER = "#e2e5ea";
  private static final String GOOD = "#1a7f37";
  private static final String BAD = "#c62828";

  private ReportMessages() {}

  // --- titles ---------------------------------------------------------------------------------

  /** {@code Daily report} or {@code Weekly report}. */
  static String kindTitle(ReportBody body) {
    return "weekly".equals(body.kind()) ? "Weekly report" : "Daily report";
  }

  /** The scope: {@code shop (prod)}, {@code All applications}, {@code All applications (prod)}. */
  static String scopeTitle(ReportBody body) {
    ReportBody.Scope s = body.scope();
    String name =
        s.appId() == null
            ? "All applications"
            : clip(s.appName() == null ? "#" + s.appId() : s.appName());
    return s.env() == null ? name : name + " (" + clip(s.env()) + ")";
  }

  /** The days: {@code 2026-12-03} or {@code 2026-11-23 to 2026-11-29}. */
  static String days(ReportBody.Period p) {
    return p.firstDay().equals(p.lastDay()) ? p.firstDay() : p.firstDay() + " to " + p.lastDay();
  }

  /** The one-line title: {@code Daily report: shop (prod), 2026-12-03}. */
  public static String title(ReportBody body) {
    return kindTitle(body) + ": " + scopeTitle(body) + ", " + days(body.period());
  }

  /** The mail subject: {@code [Argos] <title>}. */
  public static String subject(ReportBody body) {
    return "[Argos] " + oneLine(title(body));
  }

  // --- key figures ----------------------------------------------------------------------------

  /** A key figure as a message shows it. */
  record Figure(String label, String value, Change change, String previous) {}

  static List<Figure> figures(ReportBody body) {
    ReportBody.Kpis k = body.kpis();
    long[] samples = {k.requests().current(), k.requests().previous()};
    Figure requests =
        new Figure(
            "Requests",
            ReportFormat.count(k.requests().current()),
            ReportFormat.relative(
                (double) k.requests().current(),
                (double) k.requests().previous(),
                Good.NEUTRAL,
                null),
            ReportFormat.count(k.requests().previous()));
    Figure errorRate =
        new Figure(
            "Error rate",
            ReportFormat.percent(k.errorRate().current()),
            ReportFormat.points(
                k.errorRate().current(), k.errorRate().previous(), Good.DOWN, samples),
            ReportFormat.percent(k.errorRate().previous()));
    Figure p95 =
        new Figure(
            "p95 response time",
            ReportFormat.duration(k.p95Ms().current()),
            ReportFormat.relative(k.p95Ms().current(), k.p95Ms().previous(), Good.DOWN, samples),
            ReportFormat.duration(k.p95Ms().previous()));
    Figure apdex =
        new Figure(
            "Apdex",
            ReportFormat.apdex(k.apdex().current()),
            ReportFormat.relative(k.apdex().current(), k.apdex().previous(), Good.UP, samples),
            ReportFormat.apdex(k.apdex().previous()));
    Figure outages =
        new Figure(
            "Collection outages",
            ReportFormat.minutes(k.outageMinutes().current()),
            ReportFormat.relative(
                k.outageMinutes().current(), k.outageMinutes().previous(), Good.DOWN, null),
            ReportFormat.minutes(k.outageMinutes().previous()));
    return body.scope().appId() == null
        ? List.of(requests, errorRate, outages)
        : List.of(requests, errorRate, p95, apdex, outages);
  }

  // --- plain text -----------------------------------------------------------------------------

  /** The plain text body of the mail. */
  public static String mailText(ReportBody body, @Nullable String link) {
    StringBuilder sb = new StringBuilder();
    sb.append(title(body)).append('\n');
    sb.append(periodLine(body)).append("\n\n");
    for (Figure f : figures(body)) {
      sb.append(f.label())
          .append(": ")
          .append(f.value())
          .append(" (")
          .append(changeText(f.change()))
          .append(", previous ")
          .append(f.previous())
          .append(")\n");
    }
    if (!body.apps().isEmpty()) {
      sb.append("\nApplications by requests\n");
      for (ReportBody.AppRow a : first(body.apps(), 10)) {
        sb.append("- ")
            .append(clip(a.appName()))
            .append(" (")
            .append(clip(a.env()))
            .append("): ")
            .append(ReportFormat.count(a.requests().current()))
            .append(" requests, error rate ")
            .append(ReportFormat.percent(a.errorRate().current()))
            .append(", p95 ")
            .append(ReportFormat.duration(a.p95Ms().current()))
            .append('\n');
      }
    }
    textList(sb, "Services with the most time", body.topServices(), ReportMessages::serviceLine);
    textList(sb, "SQL with the most time", body.topSql(), ReportMessages::sqlLine);
    textList(sb, "Most frequent errors", body.topErrors(), ReportMessages::errorLine);
    textList(sb, "Outgoing calls", body.topHosts(), ReportMessages::hostLine);
    ReportBody.Network network = body.network();
    if (network != null) {
      sb.append("\nNetwork\n");
      for (String line : networkLines(network)) {
        sb.append(line).append('\n');
      }
      textList(
          sb,
          "Lowest device availability",
          network.lowestAvailability(),
          ReportMessages::deviceLine);
      textList(sb, "Busiest links", network.topUtilization(), ReportMessages::linkLine);
      textList(sb, "Most device downs", network.mostDowns(), ReportMessages::downsLine);
    }
    sb.append('\n').append(alertsLine(body.alerts())).append('\n');
    sb.append(deploysLine(body)).append('\n');
    for (ReportBody.Deploy d : first(body.deploys(), DEPLOYS)) {
      sb.append("- ").append(deployLine(d, body.period().timezone())).append('\n');
    }
    if (link != null) {
      sb.append("\nOpen the report in Argos: ").append(link).append('\n');
    }
    sb.append("\n-- \nSent by Argos APM\n");
    return sb.toString();
  }

  private static <T> void textList(
      StringBuilder sb, String heading, List<T> rows, Function<T, String> line) {
    if (rows.isEmpty()) {
      return;
    }
    sb.append('\n').append(heading).append('\n');
    for (T row : first(rows, ROWS)) {
      sb.append("- ").append(line.apply(row)).append('\n');
    }
  }

  static String serviceLine(ReportBody.ServiceRow s) {
    return clip(nameOr(s.service(), s.serviceId()))
        + ": total "
        + ReportFormat.duration((double) s.sumMs())
        + ", "
        + ReportFormat.count(s.requests())
        + " requests, p95 "
        + ReportFormat.duration(s.p95Ms())
        + ", error rate "
        + ReportFormat.percent(s.errorRate());
  }

  static String sqlLine(ReportBody.SqlRow q) {
    return clip(nameOr(q.sqlNormalized(), q.sqlId()))
        + ": total "
        + ReportFormat.duration((double) q.sumMs())
        + ", "
        + ReportFormat.count(q.count())
        + " executions, avg "
        + ReportFormat.duration(q.avgMs());
  }

  static String errorLine(ReportBody.ErrorRow e) {
    StringBuilder sb = new StringBuilder(clip(nameOr(e.errorClass(), e.groupId())));
    if (e.isNew()) {
      sb.append(" [new]");
    }
    if (e.regressed()) {
      sb.append(" [regressed]");
    }
    sb.append(": ").append(ReportFormat.count(e.count())).append(" times");
    if (e.messagePattern() != null && !e.messagePattern().isBlank()) {
      sb.append(", ").append(clip(e.messagePattern()));
    }
    return sb.toString();
  }

  static String hostLine(ReportBody.HostRow h) {
    return clip(nameOr(h.host(), h.hostId()))
        + ": "
        + ReportFormat.count(h.errors())
        + " errors of "
        + ReportFormat.count(h.count())
        + " calls, total "
        + ReportFormat.duration((double) h.sumMs());
  }

  /** The network section's figures (docs/26 3.1.7): availability of devices and critical links. */
  static List<String> networkLines(ReportBody.Network n) {
    return List.of(
        "Devices: "
            + ReportFormat.count(n.devices())
            + ", availability "
            + ReportFormat.percent(n.deviceAvailability())
            + ", "
            + ReportFormat.count(n.deviceDowns())
            + " device downs",
        "Critical links: "
            + ReportFormat.count(n.criticalLinks())
            + ", availability "
            + ReportFormat.percent(n.criticalLinkAvailability()));
  }

  static String deviceLine(ReportBody.NetworkDevice d) {
    return clip(d.name())
        + ": availability "
        + ReportFormat.percent(d.availability())
        + ", "
        + ReportFormat.count(d.downs())
        + " downs";
  }

  static String downsLine(ReportBody.NetworkDevice d) {
    return clip(d.name()) + ": " + ReportFormat.count(d.downs()) + " downs";
  }

  static String linkLine(ReportBody.NetworkLink l) {
    Double max = l.maxUtilization();
    Double avg = l.avgUtilization();
    return clip(l.device())
        + " "
        + clip(l.name())
        + ": peak "
        + ReportFormat.percent(max == null ? null : max / 100)
        + ", average "
        + ReportFormat.percent(avg == null ? null : avg / 100);
  }

  static String alertsLine(ReportBody.Alerts a) {
    String line =
        "Alerts: "
            + ReportFormat.count(a.critical())
            + " critical, "
            + ReportFormat.count(a.warn())
            + " warning (previous period "
            + ReportFormat.count(a.previousTotal())
            + "), "
            + ReportFormat.count(a.open())
            + " still open";
    if (a.avgTimeToAckS() != null) {
      line += ", mean time to acknowledge " + ReportFormat.duration(a.avgTimeToAckS() * 1_000);
    }
    if (a.avgTimeToResolveS() != null) {
      line += ", mean time to resolve " + ReportFormat.duration(a.avgTimeToResolveS() * 1_000);
    }
    return line;
  }

  static String deploysLine(ReportBody body) {
    int n = body.deploys().size();
    return "Deploys: " + n + (n >= 50 ? " or more" : "");
  }

  static String deployLine(ReportBody.Deploy d, String timezone) {
    String at = localDateTime(d.ts(), timezone);
    StringBuilder sb = new StringBuilder(at).append(' ').append(clip(d.appName()));
    if (d.version() != null) {
      sb.append(' ').append(clip(d.version()));
    }
    if (d.title() != null) {
      sb.append(", ").append(clip(d.title()));
    }
    return sb.toString();
  }

  static String periodLine(ReportBody body) {
    String basis = "weekly".equals(body.kind()) ? "the previous week" : "the previous day";
    return days(body.period())
        + " ("
        + body.period().timezone()
        + "), "
        + body.transactionKind()
        + " transactions, compared with "
        + basis;
  }

  private static String changeText(Change c) {
    if (ReportFormat.MISSING.equals(c.text())) {
      return "no comparison";
    }
    return "muted".equals(c.tone()) ? c.text() + ", few samples" : c.compact();
  }

  // --- HTML -----------------------------------------------------------------------------------

  /**
   * The HTML alternative of the mail: one table layout with inline styles, every value escaped, no
   * image or external reference.
   */
  public static String mailHtml(ReportBody body, @Nullable String link) {
    StringBuilder h = new StringBuilder(8_192);
    h.append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">");
    h.append("<title>").append(esc(title(body))).append("</title></head>");
    h.append("<body style=\"margin:0;padding:16px;background:#f7f8fa;color:")
        .append(TEXT)
        .append(";font-family:system-ui,-apple-system,'Segoe UI',Arial,sans-serif;")
        .append("font-size:13px;line-height:1.5\">");
    h.append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" width=\"100%\"")
        .append(" style=\"max-width:760px;margin:0 auto;background:#ffffff;border:1px solid ")
        .append(BORDER)
        .append(";border-radius:8px\"><tr><td style=\"padding:16px\">");
    h.append("<h1 style=\"margin:0 0 4px;font-size:18px;font-weight:700\">")
        .append(esc(kindTitle(body) + ": " + scopeTitle(body)))
        .append("</h1>");
    h.append("<p style=\"margin:0 0 16px;color:").append(MUTED).append("\">");
    h.append(esc(periodLine(body))).append("</p>");

    // Key figures.
    h.append(sectionTitle("Key figures"));
    h.append(tableStart());
    h.append(headRow("Figure", "This period", "Change", "Previous"));
    for (Figure f : figures(body)) {
      h.append("<tr>")
          .append(cell(esc(f.label()), false))
          .append(cell("<strong>" + esc(f.value()) + "</strong>", true))
          .append(cell(changeHtml(f.change()), true))
          .append(cell(esc(f.previous()), true))
          .append("</tr>");
    }
    h.append("</table>");

    if (!body.apps().isEmpty()) {
      h.append(sectionTitle("Applications by requests"));
      h.append(tableStart());
      h.append(headRow("Application", "Requests", "Error rate", "p95"));
      for (ReportBody.AppRow a : first(body.apps(), 10)) {
        h.append("<tr>")
            .append(cell(esc(clip(a.appName()) + " (" + clip(a.env()) + ")"), false))
            .append(cell(esc(ReportFormat.count(a.requests().current())), true))
            .append(cell(esc(ReportFormat.percent(a.errorRate().current())), true))
            .append(cell(esc(ReportFormat.duration(a.p95Ms().current())), true))
            .append("</tr>");
      }
      h.append("</table>");
    }
    htmlList(h, "Services with the most time", body.topServices(), ReportMessages::serviceLine);
    htmlList(h, "SQL with the most time", body.topSql(), ReportMessages::sqlLine);
    htmlList(h, "Most frequent errors", body.topErrors(), ReportMessages::errorLine);
    htmlList(h, "Outgoing calls", body.topHosts(), ReportMessages::hostLine);
    ReportBody.Network network = body.network();
    if (network != null) {
      h.append(sectionTitle("Network"));
      for (String line : networkLines(network)) {
        h.append("<p style=\"margin:0 0 4px\">").append(esc(line)).append("</p>");
      }
      htmlList(
          h,
          "Lowest device availability",
          network.lowestAvailability(),
          ReportMessages::deviceLine);
      htmlList(h, "Busiest links", network.topUtilization(), ReportMessages::linkLine);
      htmlList(h, "Most device downs", network.mostDowns(), ReportMessages::downsLine);
    }

    h.append(sectionTitle("Alerts and deploys"));
    h.append("<p style=\"margin:0 0 4px\">").append(esc(alertsLine(body.alerts()))).append("</p>");
    h.append("<p style=\"margin:0 0 4px\">").append(esc(deploysLine(body))).append("</p>");
    if (!body.deploys().isEmpty()) {
      h.append("<ul style=\"margin:0 0 12px;padding-left:20px\">");
      for (ReportBody.Deploy d : first(body.deploys(), DEPLOYS)) {
        h.append("<li>").append(esc(deployLine(d, body.period().timezone()))).append("</li>");
      }
      h.append("</ul>");
    }
    if (link != null) {
      h.append("<p style=\"margin:16px 0 0\"><a href=\"")
          .append(esc(link))
          .append("\" style=\"color:#2f6feb\">Open the report in Argos</a></p>");
    }
    h.append("<p style=\"margin:16px 0 0;color:")
        .append(MUTED)
        .append(";font-size:12px\">Sent by Argos APM</p>");
    h.append("</td></tr></table></body></html>");
    return h.toString();
  }

  private static <T> void htmlList(
      StringBuilder h, String heading, List<T> rows, Function<T, String> line) {
    if (rows.isEmpty()) {
      return;
    }
    h.append(sectionTitle(heading));
    h.append("<ol style=\"margin:0 0 12px;padding-left:20px\">");
    for (T row : first(rows, ROWS)) {
      h.append("<li style=\"margin:0 0 2px\">").append(esc(line.apply(row))).append("</li>");
    }
    h.append("</ol>");
  }

  private static String sectionTitle(String text) {
    return "<h2 style=\"margin:16px 0 6px;font-size:14px;font-weight:700\">" + esc(text) + "</h2>";
  }

  private static String tableStart() {
    return "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" width=\"100%\""
        + " style=\"border-collapse:collapse;margin:0 0 12px\">";
  }

  private static String headRow(String... labels) {
    StringBuilder sb = new StringBuilder("<tr>");
    for (int i = 0; i < labels.length; i++) {
      sb.append("<th style=\"text-align:")
          .append(i == 0 ? "left" : "right")
          .append(";padding:4px 8px;border-bottom:1px solid ")
          .append(BORDER)
          .append(";color:")
          .append(MUTED)
          .append(";font-weight:400;font-size:12px\">")
          .append(esc(labels[i]))
          .append("</th>");
    }
    return sb.append("</tr>").toString();
  }

  /** A cell with already escaped content. */
  private static String cell(String escaped, boolean number) {
    return "<td style=\"padding:4px 8px;border-bottom:1px solid "
        + BORDER
        + ";text-align:"
        + (number ? "right;font-variant-numeric:tabular-nums" : "left")
        + "\">"
        + escaped
        + "</td>";
  }

  private static String changeHtml(Change c) {
    if (ReportFormat.MISSING.equals(c.text())) {
      return "<span style=\"color:" + MUTED + "\">" + esc(ReportFormat.MISSING) + "</span>";
    }
    String color =
        switch (c.tone()) {
          case "good" -> GOOD;
          case "bad" -> BAD;
          default -> MUTED;
        };
    String text = "muted".equals(c.tone()) ? c.text() + " (few samples)" : c.compact();
    return "<span style=\"color:" + color + "\">" + esc(text) + "</span>";
  }

  // --- Slack and webhook ----------------------------------------------------------------------

  /** The Slack incoming webhook body: a few summary lines and the link. */
  public static String slackJson(ReportBody body, @Nullable String link) {
    StringBuilder sb = new StringBuilder();
    sb.append('*').append(slack(title(body))).append("*\n");
    StringBuilder figures = new StringBuilder();
    for (Figure f : figures(body)) {
      if (figures.length() > 0) {
        figures.append(" · ");
      }
      figures.append(f.label()).append(' ').append(f.value());
      if (!ReportFormat.MISSING.equals(f.change().text())) {
        figures.append(" (").append(changeText(f.change())).append(')');
      }
    }
    sb.append(slack(figures.toString())).append('\n');
    sb.append(slack(alertsLine(body.alerts()) + " · " + deploysLine(body)));
    if (link != null && link.indexOf('|') < 0 && link.indexOf('>') < 0) {
      sb.append("\n<").append(slack(link)).append("|Open the report in Argos>");
    }
    ObjectNode root = JSON.createObjectNode();
    root.put("text", sb.toString());
    return JSON.writeValueAsString(root);
  }

  /**
   * The webhook JSON body: {@code {schema_version: 1, report: {id, kind, app: {id, name} | null,
   * env, period: {from, to, timezone, first_day, last_day}, kpis: {<name>: {current, previous}}},
   * link}}.
   */
  public static String webhookJson(UUID reportId, ReportBody body, @Nullable String link) {
    ObjectNode root = JSON.createObjectNode();
    root.put("schema_version", SCHEMA_VERSION);
    ObjectNode report = root.putObject("report");
    report.put("id", reportId.toString());
    report.put("kind", body.kind());
    if (body.scope().appId() == null) {
      report.putNull("app");
    } else {
      ObjectNode app = report.putObject("app");
      app.put("id", body.scope().appId());
      app.put("name", body.scope().appName());
    }
    if (body.scope().env() == null) {
      report.putNull("env");
    } else {
      report.put("env", body.scope().env());
    }
    ObjectNode period = report.putObject("period");
    period.put("from", body.period().from().toString());
    period.put("to", body.period().to().toString());
    period.put("timezone", body.period().timezone());
    period.put("first_day", body.period().firstDay());
    period.put("last_day", body.period().lastDay());
    ObjectNode kpis = report.putObject("kpis");
    ReportBody.Kpis k = body.kpis();
    count(kpis, "requests", k.requests());
    count(kpis, "errors", k.errors());
    value(kpis, "error_rate", k.errorRate());
    value(kpis, "p95_ms", k.p95Ms());
    value(kpis, "apdex", k.apdex());
    value(kpis, "outage_minutes", k.outageMinutes());
    ObjectNode alerts = report.putObject("alerts");
    alerts.put("critical", body.alerts().critical());
    alerts.put("warn", body.alerts().warn());
    alerts.put("open", body.alerts().open());
    if (link == null) {
      root.putNull("link");
    } else {
      root.put("link", link);
    }
    return JSON.writeValueAsString(root);
  }

  private static void count(ObjectNode parent, String name, ReportBody.Count c) {
    ObjectNode n = parent.putObject(name);
    n.put("current", c.current());
    n.put("previous", c.previous());
  }

  private static void value(ObjectNode parent, String name, ReportBody.Value v) {
    ObjectNode n = parent.putObject(name);
    if (v.current() == null) {
      n.putNull("current");
    } else {
      n.put("current", v.current());
    }
    if (v.previous() == null) {
      n.putNull("previous");
    } else {
      n.put("previous", v.previous());
    }
  }

  // --- text helpers ---------------------------------------------------------------------------

  /**
   * A collected string for a message: control characters replaced by spaces, at most {@value
   * #MAIL_TEXT_MAX} characters (cut with an ellipsis).
   */
  public static String clip(@Nullable String s) {
    if (s == null) {
      return ReportFormat.MISSING;
    }
    StringBuilder sb = new StringBuilder(Math.min(s.length(), MAIL_TEXT_MAX + 1));
    int count = 0;
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      i += Character.charCount(cp);
      if (count == MAIL_TEXT_MAX) {
        sb.append('…');
        return sb.toString();
      }
      sb.appendCodePoint(Character.isISOControl(cp) ? ' ' : cp);
      count++;
    }
    return sb.toString();
  }

  /** HTML escaping of text and attribute values ({@code & < > " '}). */
  public static String esc(String s) {
    StringBuilder sb = new StringBuilder(s.length() + 16);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '&' -> sb.append("&amp;");
        case '<' -> sb.append("&lt;");
        case '>' -> sb.append("&gt;");
        case '"' -> sb.append("&quot;");
        case '\'' -> sb.append("&#39;");
        default -> sb.append(Character.isISOControl(c) && c != '\n' && c != '\t' ? ' ' : c);
      }
    }
    return sb.toString();
  }

  private static String slack(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static String oneLine(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      sb.append(Character.isISOControl(c) ? ' ' : c);
    }
    String out = sb.toString().strip();
    return out.length() > 200 ? out.substring(0, 200) : out;
  }

  private static String nameOr(@Nullable String name, String key) {
    return name == null || name.isBlank() ? "#" + key : name;
  }

  private static <T> List<T> first(List<T> rows, int n) {
    return rows.size() <= n ? rows : rows.subList(0, n);
  }

  /** {@code yyyy-MM-dd HH:mm} in {@code timezone} (UTC when the zone is unknown). */
  static String localDateTime(Instant at, String timezone) {
    ZoneId zone;
    try {
      zone = ZoneId.of(timezone);
    } catch (DateTimeException e) {
      zone = ZoneOffset.UTC;
    }
    return LOCAL_MINUTE.format(at.atZone(zone));
  }
}
