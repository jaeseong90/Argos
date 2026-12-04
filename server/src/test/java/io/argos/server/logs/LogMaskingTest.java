/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.session.api.IpMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The server's second masking of log lines (ADR-0010 C-280 (4), 12 §3.5). */
@Tag("req:SEC-36")
@Tag("req:F-S13")
class LogMaskingTest {

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "email | user kim@example.com logged | user <email> logged",
        "phone | 010 1234 5678 | <phone>",
        "rrn | 9001011234567 | <rrn>",
        "card | 4111-1111-1111-1111 | <card>",
        "password | password=abc | password=****",
        "json token | {\"api_key\": \"k-1\"} | {\"api_key\": \"****\"}",
        "bearer | Bearer abcdefghijkl | Bearer ****",
        "argos token | argos_AbCdEf0123456789ghIJKL | argos_****",
        "kept | nothing to see here | nothing to see here"
      })
  @DisplayName("T-SV-063a the built-in rules of the agent, applied again by the server")
  void rules(String name, String input, String expected) {
    assertThat(LogMasking.mask(input, IpMode.MASKED)).as(name).isEqualTo(expected);
  }

  @Test
  @DisplayName("T-SV-063a IPv4 by the session's IP mode; masking twice changes nothing")
  void ipAndIdempotent() {
    String line = "from 203.0.113.9 password=x";
    assertThat(LogMasking.mask(line, IpMode.FULL)).isEqualTo("from 203.0.113.9 password=****");
    assertThat(LogMasking.mask(line, IpMode.MASKED)).isEqualTo("from 203.0.113.0 password=****");
    assertThat(LogMasking.mask(line, IpMode.OFF)).isEqualTo("from <ip> password=****");
    String once = LogMasking.mask(line, IpMode.MASKED);
    assertThat(LogMasking.mask(once, IpMode.MASKED)).isEqualTo(once);
    assertThat(LogMasking.mask(null, IpMode.OFF)).isNull();
  }
}
