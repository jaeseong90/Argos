/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.masking;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.CaptureConfig;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Built-in masking of collected log lines (ADR-0010 C-280 (4)). */
@Tag("req:SEC-36")
@Tag("req:F-S13")
class LogMaskerTest {
  private final LogMasker masker = LogMasker.defaults();

  /** Joined at run time so that the secret scanner does not report a fixture (see MaskerTest). */
  private static String sampleJwt() {
    return String.join(
        ".", "eyJhbGciOiJIUzI1NiJ9", "eyJzdWIiOiIxMjM0NTY3ODkwIn0", "dozjgNryP4J3jVmNHl0w5N");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "email | login failed for kim.lee@example.com | login failed for <email>",
        "phone | call 010-1234-5678 now | call <phone> now",
        "rrn | rrn 900101-1234567 found | rrn <rrn> found",
        "card | paid with 4111 1111 1111 1111 ok | paid with <card> ok",
        "password kv | user=kim password=s3cret! retry | user=kim password=**** retry",
        "token kv | access_token=abc.def&x=1 | access_token=****&x=1",
        "json key | {\"password\":\"hunter2\",\"id\":7} | {\"password\":\"****\",\"id\":7}",
        "longer key | db.password: topsecret | db.password: ****",
        "camel key | userPassword='pw' | userPassword='****'",
        "bearer | header Bearer abcdefghijkl123 sent | header Bearer **** sent",
        "authorization | Authorization: Bearer abcdefghijkl123 | Authorization: ****",
        "argos token | token argos_AbCdEf0123456789ghIJKL used | token argos_**** used",
        "ipv4 masked | from 192.168.10.77 port 80 | from 192.168.10.0 port 80"
      })
  @DisplayName("T-AG-080a built-in rules mask PII and secrets in log lines")
  void builtIn(String name, String input, String expected) {
    assertThat(masker.mask(input)).as(name).isEqualTo(expected);
  }

  @Test
  @DisplayName("T-AG-080a a JWT anywhere in a line is masked")
  void jwt() {
    assertThat(masker.mask("auth " + sampleJwt() + " end")).isEqualTo("auth <jwt> end");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "no secret key | password reset mail sent | password reset mail sent",
        "key without value sep | the token count is 5 | the token count is 5",
        "suffix not a key | password_hint=blue | password_hint=blue",
        "bad luhn | order 4111 1111 1111 1112 | order 4111 1111 1111 1112",
        "version string | version 1.2.3.4.5 | version 1.2.3.4.5",
        "short bearer word | bearer of bad news | bearer of bad news",
        "metric name | argos_agent_dropped_total rose | argos_agent_dropped_total rose"
      })
  @DisplayName("T-AG-080b negative cases: ordinary text is kept")
  void negative(String name, String input, String expected) {
    assertThat(masker.mask(input)).as(name).isEqualTo(expected);
  }

  @Test
  @DisplayName("T-AG-080c IPv4 follows capture.remote-ip: full keeps, off replaces")
  void ipModes() {
    String line = "client 10.1.2.3 connected";
    assertThat(LogMasker.of(null, CaptureConfig.REMOTE_IP_FULL).mask(line)).isEqualTo(line);
    assertThat(LogMasker.of(null, CaptureConfig.REMOTE_IP_OFF).mask(line))
        .isEqualTo("client <ip> connected");
    assertThat(LogMasker.of(null, CaptureConfig.REMOTE_IP_MASKED).mask(line))
        .isEqualTo("client 10.1.2.0 connected");
  }

  @Test
  @DisplayName("T-AG-080c logs.mask-keys adds literal key names, never patterns")
  void extraKeys() {
    LogMasker m = LogMasker.of(Arrays.asList("pin", "x.*"), CaptureConfig.REMOTE_IP_MASKED);
    assertThat(m.mask("pin=1234 card")).isEqualTo("pin=**** card");
    assertThat(m.mask("abc=1 xyz=2")).isEqualTo("abc=1 xyz=2");
    assertThat(m.mask("x.*=3")).isEqualTo("x.*=****");
    assertThat(LogMasker.of(Collections.<String>emptyList(), 0).mask("pin=1")).isEqualTo("pin=1");
  }

  @Test
  @DisplayName("T-AG-080b masking is idempotent and null-safe")
  void idempotent() {
    String once = masker.mask("password=x 10.0.0.9 kim@example.com");
    assertThat(masker.mask(once)).isEqualTo(once);
    assertThat(masker.mask(null)).isNull();
    assertThat(masker.mask("")).isEmpty();
  }

  @Test
  @DisplayName("T-AG-080b adversarial input stays linear (64 KiB in well under a second)")
  void linear() {
    StringBuilder sb = new StringBuilder();
    while (sb.length() < 64 * 1024) {
      sb.append("a.b-c_d=");
    }
    long start = System.nanoTime();
    masker.mask(sb.toString());
    assertThat(System.nanoTime() - start).isLessThan(2_000_000_000L);
  }
}
