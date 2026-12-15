/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.logs.api.LogLine.Level;
import io.argos.server.session.api.IpMode;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The nginx access and error log parsers of the host agent logs (ADR-0011 C-340, docs/23 section
 * 4): the combined format and its extensions, the error log's severity and upstream failure cause,
 * and the personal data rules (addresses by the IP mode, remote user and query values masked).
 */
@Tag("req:C-340")
class NginxLogParsersTest {

  private static final String SEED = "ARGOSSEEDNGINX";

  private static final String EXTENDED =
      "203.0.113.7 - alice [14/Dec/2026:10:00:00 +0900] \"GET /api/orders?id="
          + SEED
          + "&token=abc HTTP/1.1\" 502 157 \"https://shop.example/cart?coupon="
          + SEED
          + "\" \"Mozilla/5.0 (X11)\" \"198.51.100.9, 10.0.0.1\" rt=0.532 urt=\"0.530\""
          + " ua=\"10.0.1.5:8080\" us=\"502\" rl=812";

  @Test
  @DisplayName(
      "T-SV-753: an extended access line gives method, path, status and its class, bytes,"
          + " referer and user agent, request and upstream times, upstream address and status,"
          + " request length and X-Forwarded-For; the line time is $time_local; 5xx is ERROR")
  void accessExtended() {
    NginxAccessLog.Parsed p = NginxAccessLog.parse(EXTENDED, IpMode.FULL);
    assertThat(p).isNotNull();
    assertThat(p.level()).isEqualTo(Level.ERROR);
    assertThat(p.status()).isEqualTo(502);
    assertThat(p.tsMs()).isEqualTo(Instant.parse("2026-12-14T01:00:00Z").toEpochMilli());
    assertThat(p.requestTimeSeconds()).isEqualTo(0.532);
    assertThat(p.attributes())
        .containsEntry(Attributes.CLIENT_IP, "203.0.113.7")
        .containsEntry(Attributes.METHOD, "GET")
        .containsEntry(Attributes.PATH, "/api/orders")
        .containsEntry(Attributes.STATUS, "502")
        .containsEntry(Attributes.STATUS_CLASS, "5xx")
        .containsEntry(Attributes.BYTES_SENT, "157")
        .containsEntry(Attributes.REFERER, "https://shop.example/cart")
        .containsEntry(Attributes.USER_AGENT, "Mozilla/5.0 (X11)")
        .containsEntry(Attributes.FORWARDED_FOR, "198.51.100.9, 10.0.0.1")
        .containsEntry(Attributes.REQUEST_TIME, "0.532")
        .containsEntry(Attributes.UPSTREAM_RESPONSE_TIME, "0.530")
        .containsEntry(Attributes.UPSTREAM_ADDR, "10.0.1.5:8080")
        .containsEntry(Attributes.UPSTREAM_STATUS, "502")
        .containsEntry(Attributes.REQUEST_LENGTH, "812");
    assertThat(p.attributes()).hasSizeLessThanOrEqualTo(Attributes.MAX_ATTRIBUTES);
  }

  @Test
  @DisplayName(
      "T-SV-754: personal data of an access line: in masked mode the client, forwarded and"
          + " upstream addresses lose their last IPv4 octet (IPv6: all but 48 bits), in off mode"
          + " they are <ip>; the remote user and every query value never reach message or"
          + " attributes")
  void accessPersonalData() {
    NginxAccessLog.Parsed masked = NginxAccessLog.parse(EXTENDED, IpMode.MASKED);
    assertThat(masked).isNotNull();
    assertThat(masked.message())
        .startsWith("203.0.113.0 - **** [14/Dec/2026:10:00:00 +0900]")
        .contains("\"GET /api/orders?id=****&token=**** HTTP/1.1\" 502 157")
        .contains("\"https://shop.example/cart\"")
        .contains("\"198.51.100.0, 10.0.0.0\"")
        .contains("ua=\"10.0.1.0:8080\"")
        .doesNotContain(SEED)
        .doesNotContain("alice")
        .doesNotContain("203.0.113.7")
        .doesNotContain("198.51.100.9");
    assertThat(masked.attributes())
        .containsEntry(Attributes.CLIENT_IP, "203.0.113.0")
        .containsEntry(Attributes.FORWARDED_FOR, "198.51.100.0, 10.0.0.0")
        .containsEntry(Attributes.UPSTREAM_ADDR, "10.0.1.0:8080");
    assertThat(String.join(" ", masked.attributes().values())).doesNotContain(SEED);

    NginxAccessLog.Parsed off = NginxAccessLog.parse(EXTENDED, IpMode.OFF);
    assertThat(off).isNotNull();
    assertThat(off.attributes())
        .containsEntry(Attributes.CLIENT_IP, LogText.NO_IP)
        .containsEntry(Attributes.FORWARDED_FOR, "<ip>, <ip>");
    assertThat(off.message()).doesNotContainPattern("\\d+\\.\\d+\\.\\d+\\.\\d+");

    String v6 =
        "2001:db8:abcd:12::1 - - [14/Dec/2026:10:00:00 +0000] \"POST /login HTTP/2.0\" 401 0"
            + " \"-\" \"curl/8.0\"";
    NginxAccessLog.Parsed p6 = NginxAccessLog.parse(v6, IpMode.MASKED);
    assertThat(p6).isNotNull();
    assertThat(p6.attributes()).containsEntry(Attributes.CLIENT_IP, "2001:db8:abcd::");
    assertThat(p6.level()).isEqualTo(Level.WARN);
    assertThat(p6.attributes()).doesNotContainKey(Attributes.REFERER);
    assertThat(p6.message()).doesNotContain("12::1");
  }

  @Test
  @DisplayName(
      "T-SV-753a: the plain combined format, the packages' main format with X-Forwarded-For and a"
          + " format ending in a bare $request_time are read; other lines are not access lines")
  void accessFormats() {
    NginxAccessLog.Parsed combined =
        NginxAccessLog.parse(
            "10.0.0.1 - - [14/Dec/2026:10:00:00 +0000] \"GET / HTTP/1.1\" 200 612 \"-\""
                + " \"Wget\"",
            IpMode.FULL);
    assertThat(combined).isNotNull();
    assertThat(combined.level()).isEqualTo(Level.INFO);
    assertThat(combined.requestTimeSeconds()).isNaN();
    assertThat(combined.attributes()).doesNotContainKey(Attributes.FORWARDED_FOR);

    NginxAccessLog.Parsed timed =
        NginxAccessLog.parse(
            "10.0.0.1 - - [14/Dec/2026:10:00:00 +0000] \"GET /a HTTP/1.1\" 304 0 \"-\" \"Wget\""
                + " \"-\" 0.004",
            IpMode.FULL);
    assertThat(timed).isNotNull();
    assertThat(timed.requestTimeSeconds()).isEqualTo(0.004);
    assertThat(timed.attributes())
        .containsEntry(Attributes.STATUS_CLASS, "3xx")
        .doesNotContainKey(Attributes.FORWARDED_FOR);

    NginxAccessLog.Parsed common =
        NginxAccessLog.parse(
            "10.0.0.1 - - [14/Dec/2026:10:00:00 +0000] \"GET /b HTTP/1.0\" 200 -", IpMode.FULL);
    assertThat(common).isNotNull();
    assertThat(common.attributes()).doesNotContainKey(Attributes.BYTES_SENT);

    assertThat(NginxAccessLog.parse("not an access line", IpMode.FULL)).isNull();
    assertThat(NginxAccessLog.parse("", IpMode.FULL)).isNull();
    assertThat(NginxAccessLog.statusClass(99)).isEqualTo("other");
    assertThat(NginxAccessLog.statusClass(504)).isEqualTo("5xx");
  }

  @Test
  @DisplayName(
      "T-SV-753b: long and hostile lines are refused or read in linear time (16 KiB bound, no"
          + " backtracking)")
  void accessBounds() {
    assertThat(NginxAccessLog.parse("x".repeat(NginxAccessLog.MAX_LINE + 1), IpMode.FULL)).isNull();
    String hostile =
        "1.2.3.4 - - [14/Dec/2026:10:00:00 +0000] \"" + "\\\" ".repeat(5_000) + "\" 200 1";
    long started = System.nanoTime();
    for (int i = 0; i < 20; i++) {
      NginxAccessLog.parse(hostile, IpMode.MASKED);
      NginxAccessLog.parse("1.2.3.4 - - [" + "1".repeat(16_000), IpMode.MASKED);
      NginxErrorLog.parse(
          "2026/12/14 10:00:00 [error] 1#1: " + ", client: ".repeat(1_400), IpMode.MASKED);
    }
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
  }

  @Test
  @DisplayName(
      "T-SV-755: an error line gives the level of its severity, the upstream failure cause, the"
          + " client (by the IP mode), server, request path and upstream without query values")
  void errorLog() {
    String line =
        "2026/12/14 10:00:00 [error] 1234#1234: *5678 connect() failed (111: Connection refused)"
            + " while connecting to upstream, client: 203.0.113.7, server: shop.example, request:"
            + " \"GET /api/orders?id="
            + SEED
            + " HTTP/1.1\", upstream: \"http://10.0.1.5:8080/api/orders?id="
            + SEED
            + "\", host: \"shop.example\"";
    NginxErrorLog.Parsed p = NginxErrorLog.parse(line, IpMode.MASKED);
    assertThat(p).isNotNull();
    assertThat(p.level()).isEqualTo(Level.ERROR);
    assertThat(p.attributes())
        .containsEntry(Attributes.SEVERITY, "error")
        .containsEntry(Attributes.UPSTREAM_FAILURE, "connection_refused")
        .containsEntry(Attributes.CLIENT_IP, "203.0.113.0")
        .containsEntry(Attributes.SERVER_NAME, "shop.example")
        .containsEntry(Attributes.METHOD, "GET")
        .containsEntry(Attributes.PATH, "/api/orders")
        .containsEntry(Attributes.UPSTREAM, "http://10.0.1.0:8080/api/orders")
        .containsEntry(Attributes.HOST_HEADER, "shop.example");
    assertThat(p.message())
        .startsWith("2026/12/14 10:00:00 [error] 1234#1234: *5678 connect() failed")
        .contains("client: 203.0.113.0,")
        .contains("request: \"GET /api/orders?id=**** HTTP/1.1\"")
        .doesNotContain(SEED)
        .doesNotContain("203.0.113.7");

    assertThat(
            NginxErrorLog.parse(
                    "2026/12/14 10:00:01 [error] 1#1: *9 upstream timed out (110: Connection timed"
                        + " out) while reading response header from upstream, client: 10.0.0.1",
                    IpMode.FULL)
                .attributes())
        .containsEntry(Attributes.UPSTREAM_FAILURE, "timed_out");
    assertThat(
            NginxErrorLog.parse(
                    "2026/12/14 10:00:01 [error] 1#1: *9 no live upstreams while connecting to"
                        + " upstream, client: 10.0.0.1",
                    IpMode.FULL)
                .attributes())
        .containsEntry(Attributes.UPSTREAM_FAILURE, "no_live_upstreams");
    assertThat(
            NginxErrorLog.parse(
                    "2026/12/14 10:00:01 [error] 1#1: *9 upstream prematurely closed connection"
                        + " while reading response header from upstream",
                    IpMode.FULL)
                .attributes())
        .containsEntry(Attributes.UPSTREAM_FAILURE, "prematurely_closed");
    NginxErrorLog.Parsed warn =
        NginxErrorLog.parse(
            "2026/12/14 10:00:02 [warn] 1#1: *10 an upstream response is buffered to a temporary"
                + " file /var/cache/nginx/proxy_temp/1/00/0000000001",
            IpMode.FULL);
    assertThat(warn.level()).isEqualTo(Level.WARN);
    assertThat(warn.attributes()).doesNotContainKey(Attributes.UPSTREAM_FAILURE);
    // a refused connection that is no upstream's (no "upstream" in the line) is no upstream cause
    assertThat(
            NginxErrorLog.failure(
                "connect() to unix:/run/php.sock failed (111: Connection" + " refused)"))
        .isNull();
    assertThat(NginxErrorLog.level("crit")).isEqualTo(Level.ERROR);
    assertThat(NginxErrorLog.level("emerg")).isEqualTo(Level.ERROR);
    assertThat(NginxErrorLog.level("notice")).isEqualTo(Level.INFO);
    assertThat(NginxErrorLog.parse("PHP message: x", IpMode.FULL)).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-754a: address masking keeps ports and brackets, reads IPv4-mapped IPv6, and leaves"
          + " names alone; query values are masked, keys kept, fragments dropped")
  void text() {
    assertThat(LogText.ip("10.1.2.3:8080", IpMode.MASKED)).isEqualTo("10.1.2.0:8080");
    assertThat(LogText.ip("[2001:db8:1:2::5]:443", IpMode.MASKED)).isEqualTo("[2001:db8:1::]:443");
    assertThat(LogText.ip("::ffff:192.0.2.9", IpMode.MASKED)).isEqualTo("192.0.2.0");
    assertThat(LogText.ip("unix:/run/app.sock", IpMode.MASKED)).isEqualTo("unix:/run/app.sock");
    assertThat(LogText.ip("backend.internal:8080", IpMode.OFF)).isEqualTo("backend.internal:8080");
    assertThat(LogText.ip("10.1.2.3", IpMode.FULL)).isEqualTo("10.1.2.3");
    assertThat(LogText.ipList("10.0.0.1:80, 10.0.0.2:80 : 10.0.0.3:80", IpMode.MASKED))
        .isEqualTo("10.0.0.0:80, 10.0.0.0:80 : 10.0.0.0:80");
    assertThat(LogText.maskQuery("/a?x=1&y&z=#frag")).isEqualTo("/a?x=****&****&z=****");
    assertThat(LogText.maskQuery("/a#frag")).isEqualTo("/a");
    assertThat(LogText.url("https://user:pw@10.2.3.4:8443/p?q=1", IpMode.MASKED))
        .isEqualTo("https://10.2.3.0:8443/p");
    assertThat(LogText.value("a\tb\u0000c", 3)).isEqualTo("a b");
  }
}
