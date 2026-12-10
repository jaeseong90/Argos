/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SV-061c: what a scheduled report sends (ADR-0010 C-275 (4)): the HTML mail escapes every
 * collected string (no element, attribute or script of collected text survives), has no image,
 * stylesheet, script or external address (O-P01 no phone-home: the only link is the report page of
 * this server), and cuts collected strings to 120 characters; the text mail, the Slack summary and
 * the signed webhook JSON carry the same figures.
 */
@Tag("req:F-S12")
@Tag("req:O-P01")
@Tag("req:SEC-60")
class ReportMessagesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String LINK = "https://argos.example.test/reports/2b1e4c4e-4b7b-4f6e-9a07";
  private static final Pattern URL = Pattern.compile("(?i)(https?:)?//[a-z0-9.\\-]+");

  @Test
  @DisplayName(
      "T-SV-061c HTML mail: collected strings are escaped text, no <script>, no image, no"
          + " external reference; the only address is the report link")
  void htmlEscapesEverything() {
    String html = ReportMessages.mailHtml(ReportSamples.app(), LINK);

    assertThat(html).doesNotContainIgnoringCase("<script");
    assertThat(html).doesNotContainIgnoringCase("<img");
    assertThat(html).doesNotContainIgnoringCase("<link");
    assertThat(html).doesNotContainIgnoringCase("<style");
    assertThat(html).doesNotContainIgnoringCase("<iframe");
    assertThat(html).doesNotContainIgnoringCase("onerror=\"");
    assertThat(html).doesNotContainIgnoringCase("src=\"");
    assertThat(html).doesNotContainIgnoringCase("url(");
    assertThat(html).doesNotContainIgnoringCase("@import");
    assertThat(html).contains("GET /orders&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;");
    assertThat(html).contains("&lt;img src=&quot;https://evil.example/p.png&quot;");
    assertThat(html).contains("com.example.Boom&quot;&gt;&lt;a href=&quot;http://evil.example");
    assertThat(html).contains("shop&lt;b&gt; (prod)");
    assertThat(html).contains("1.4.2&amp;&lt;x&gt;");

    // Every address in the HTML is the report link (escaped strings may name hosts, but only as
    // text after "&quot;", never as an attribute value the client would load or follow).
    Matcher hrefs = Pattern.compile("href=\"([^\"]*)\"").matcher(html);
    int links = 0;
    while (hrefs.find()) {
      assertThat(hrefs.group(1)).isEqualTo(LINK);
      links++;
    }
    assertThat(links).isEqualTo(1);
    assertThat(html).doesNotContain("href=\"http://evil");
  }

  @Test
  @DisplayName("T-SV-061c without argos.web.public-url the mail has no link and no address at all")
  void noLinkWithoutPublicUrl() {
    String html = ReportMessages.mailHtml(ReportSamples.all(), null);
    assertThat(html).doesNotContain("href=");
    Matcher m = URL.matcher(html);
    assertThat(m.find()).as("no address in %s", html).isFalse();
    assertThat(ReportMessages.mailText(ReportSamples.all(), null))
        .doesNotContain("Open the report");
  }

  @Test
  @DisplayName("T-SV-061c collected strings are cut to 120 characters in every message")
  void clipped() {
    String text = ReportMessages.mailText(ReportSamples.app(), LINK);
    assertThat(text).doesNotContain("h".repeat(121));
    assertThat(text).contains("h".repeat(120) + "…");
    assertThat(ReportMessages.mailHtml(ReportSamples.app(), LINK)).doesNotContain("h".repeat(121));
    assertThat(ReportMessages.clip("a\u0000b\nc")).isEqualTo("a b c");
  }

  @Test
  @DisplayName(
      "T-SV-061c subject and text: title, period, figures with the 15 §13.1 change rules, top"
          + " lists with new/regressed flags, alerts and deploys")
  void text() {
    assertThat(ReportMessages.subject(ReportSamples.app()))
        .isEqualTo("[Argos] Daily report: shop<b> (prod), 2026-12-03");
    assertThat(ReportMessages.subject(ReportSamples.all()))
        .isEqualTo("[Argos] Weekly report: All applications, 2026-11-23 to 2026-11-29");
    String text = ReportMessages.mailText(ReportSamples.app(), LINK);
    assertThat(text).contains("Requests: 2,400 (▲ +20%, previous 2,000)");
    assertThat(text).contains("Error rate: 2.00% (▲ +1.00pp, previous 1.00%)");
    assertThat(text).contains("p95 response time: 812ms (▲ +16%, previous 700ms)");
    assertThat(text).contains("Apdex: 0.94 (▼ −1.1%, previous 0.95)");
    assertThat(text).contains("Collection outages: 12m 30s (no comparison, previous 0ms)");
    assertThat(text).contains("[new]");
    assertThat(text).contains("Alerts: 1 critical, 2 warning (previous period 1), 1 still open");
    assertThat(text).contains("2026-12-03 11:00 shop 1.4.2&<x>, release");
    assertThat(text).contains("Open the report in Argos: " + LINK);

    String all = ReportMessages.mailText(ReportSamples.all(), null);
    assertThat(all).doesNotContain("p95 response time").doesNotContain("Apdex");
    assertThat(all).contains("Applications by requests");
  }

  @Test
  @DisplayName("T-SV-061c Slack: escaped summary lines and the link")
  void slack() {
    JsonNode body = JSON.readTree(ReportMessages.slackJson(ReportSamples.app(), LINK));
    String text = body.path("text").asString();
    assertThat(text).startsWith("*Daily report: shop&lt;b&gt; (prod), 2026-12-03*\n");
    assertThat(text).contains("Requests 2,400 (▲ +20%)");
    assertThat(text).endsWith("<" + LINK + "|Open the report in Argos>");
    assertThat(text).doesNotContain("<b>");
  }

  @Test
  @DisplayName(
      "T-SV-061c webhook: {schema_version: 1, report: {id, kind, app, env, period, kpis}, link}")
  void webhook() {
    UUID id = UUID.fromString("2b1e4c4e-4b7b-4f6e-9a07-0c1d2e3f4a5b");
    JsonNode body = JSON.readTree(ReportMessages.webhookJson(id, ReportSamples.app(), LINK));
    assertThat(body.path("schema_version").asInt()).isEqualTo(1);
    JsonNode report = body.path("report");
    assertThat(report.path("id").asString()).isEqualTo(id.toString());
    assertThat(report.path("kind").asString()).isEqualTo("daily");
    assertThat(report.path("app").path("id").asInt()).isEqualTo(3);
    assertThat(report.path("app").path("name").asString()).isEqualTo("shop<b>");
    assertThat(report.path("env").asString()).isEqualTo("prod");
    assertThat(report.path("period").path("timezone").asString()).isEqualTo("Asia/Seoul");
    assertThat(report.path("period").path("first_day").asString()).isEqualTo("2026-12-03");
    assertThat(report.path("kpis").path("requests").path("current").asLong()).isEqualTo(2_400);
    assertThat(report.path("kpis").path("error_rate").path("previous").asDouble()).isEqualTo(0.01);
    assertThat(body.path("link").asString()).isEqualTo(LINK);

    JsonNode all = JSON.readTree(ReportMessages.webhookJson(id, ReportSamples.all(), null));
    assertThat(all.path("report").path("app").isNull()).isTrue();
    assertThat(all.path("report").path("kpis").path("p95_ms").path("current").isNull()).isTrue();
    assertThat(all.path("link").isNull()).isTrue();
  }

  @Test
  @Tag("req:C-327")
  @DisplayName(
      "T-SV-514a network section of an all-applications report in the mails: device and critical"
          + " link figures, lowest availability, busiest links and most downs, names escaped;"
          + " none without the section")
  void networkSection() {
    ReportBody.Network network =
        new ReportBody.Network(
            12,
            0.9991,
            4,
            0.95,
            7,
            List.of(new ReportBody.NetworkDevice("501", "edge<b>fw</b>", 0.9, 5)),
            List.of(new ReportBody.NetworkLink("601", "core-sw-1", "Gi1/0/1<i>", 73.5, 20.0)),
            List.of(new ReportBody.NetworkDevice("501", "edge<b>fw</b>", null, 5)));
    ReportBody body = ReportSamples.all().withNetwork(network);

    String text = ReportMessages.mailText(body, LINK);
    assertThat(text).contains("Network");
    assertThat(text).contains("Devices: 12, availability 99.9%, 7 device downs");
    assertThat(text).contains("Critical links: 4, availability 95.0%");
    assertThat(text).contains("Lowest device availability");
    assertThat(text).contains("edge<b>fw</b>: availability 90.0%, 5 downs");
    assertThat(text).contains("Busiest links");
    assertThat(text).contains("core-sw-1 Gi1/0/1<i>: peak 73.5%");
    assertThat(text).contains("Most device downs");

    String html = ReportMessages.mailHtml(body, LINK);
    assertThat(html).contains("edge&lt;b&gt;fw&lt;/b&gt;");
    assertThat(html).contains("Gi1/0/1&lt;i&gt;");
    assertThat(html).doesNotContain("<b>fw</b>");
    assertThat(html).doesNotContain("Gi1/0/1<i>");

    assertThat(ReportMessages.mailText(ReportSamples.all(), LINK)).doesNotContain("Busiest links");
    assertThat(ReportMessages.mailHtml(ReportSamples.all(), LINK)).doesNotContain("Busiest links");
  }
}
