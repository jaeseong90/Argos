/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-061f: the mail of a scheduled report (ADR-0010 C-275 (4)) is {@code multipart/alternative}
 * with a plain text part and an HTML part, both UTF-8 in base64 (7-bit transport, no dot-stuffing
 * issue), and one final dot.
 */
@Tag("req:F-S12")
@Tag("req:SEC-54")
class SmtpAlternativeMessageTest {

  @Test
  @DisplayName("T-SV-061f multipart/alternative: text then HTML, base64 UTF-8, ASCII on the wire")
  void alternative() {
    String text = "Requests: 1,234\n.\nAnwendung 한글";
    String html = "<p>Requests: <strong>1,234</strong> 한글</p>";
    byte[] data =
        SmtpClient.alternativeMessage(
            "argos@example.test", List.of("ops@example.test"), "[Argos] Daily report", text, html);
    String wire = new String(data, StandardCharsets.US_ASCII);
    assertThat(wire.chars().allMatch(c -> c < 0x80)).isTrue();
    assertThat(wire).contains("MIME-Version: 1.0\r\n");
    Matcher m = Pattern.compile("boundary=\"([^\"]+)\"").matcher(wire);
    assertThat(m.find()).isTrue();
    String boundary = m.group(1);
    assertThat(wire).endsWith("--" + boundary + "--\r\n.\r\n");
    String[] parts = wire.split("--" + Pattern.quote(boundary) + "(--)?\r\n", -1);
    List<String> bodies = new ArrayList<>();
    List<String> types = new ArrayList<>();
    for (int i = 1; i < parts.length - 1; i++) {
      String part = parts[i];
      int split = part.indexOf("\r\n\r\n");
      types.add(part.substring(0, split));
      bodies.add(
          new String(
              Base64.getMimeDecoder().decode(part.substring(split + 4).strip()),
              StandardCharsets.UTF_8));
    }
    assertThat(types).hasSize(2);
    assertThat(types.get(0)).contains("Content-Type: text/plain; charset=UTF-8");
    assertThat(types.get(1)).contains("Content-Type: text/html; charset=UTF-8");
    assertThat(bodies.get(0)).isEqualTo(text.replace("\n", "\r\n"));
    assertThat(bodies.get(1)).isEqualTo(html);
    // A line with a lone dot never reaches the wire unencoded.
    assertThat(wire).doesNotContain("\r\n.\r\nAnwendung");
  }
}
