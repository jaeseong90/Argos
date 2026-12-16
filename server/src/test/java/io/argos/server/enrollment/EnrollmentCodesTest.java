/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The enrollment code format, the install commands and the refusal counter of the one-command
 * installation (docs/27 section 3.3.14, ADR-0011 C-346, SEC-147).
 */
@Tag("req:C-346")
@Tag("req:SEC-147")
class EnrollmentCodesTest {

  @Test
  @DisplayName(
      "T-SV-901 a code is argos_e_ and 32 base32 characters (160 random bits); only the SHA-256"
          + " and the 12-character prefix are derived; a malformed value is never echoed")
  void codeFormat() {
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < 2_000; i++) {
      String code = EnrollmentCodes.generate();
      assertThat(code).hasSize(40).startsWith("argos_e_").matches("argos_e_[A-Z2-7]{32}");
      assertThat(EnrollmentCodes.isWellFormed(code)).isTrue();
      assertThat(seen.add(code)).as("unique").isTrue();
      assertThat(EnrollmentCodes.displayPrefix(code)).isEqualTo(code.substring(0, 12));
      assertThat(EnrollmentCodes.hash(code).hex()).hasSize(64).matches("[0-9a-f]{64}");
    }
    // every base32 character appears: the generator uses the whole alphabet
    Set<Character> chars = new HashSet<>();
    seen.forEach(c -> c.substring(8).chars().forEach(ch -> chars.add((char) ch)));
    assertThat(chars).hasSize(32);
    assertThat(EnrollmentCodes.isWellFormed(null)).isFalse();
    assertThat(EnrollmentCodes.isWellFormed("argos_e_" + "a".repeat(32)))
        .as("lower case")
        .isFalse();
    assertThat(EnrollmentCodes.isWellFormed("argos_e_" + "A".repeat(31))).as("short").isFalse();
    assertThat(EnrollmentCodes.isWellFormed("argos_e_" + "1".repeat(32)))
        .as("not base32")
        .isFalse();
    assertThat(EnrollmentCodes.isWellFormed("argos_h_" + "A".repeat(32)))
        .as("host token")
        .isFalse();
    assertThat(EnrollmentCodes.displayPrefix("argos_e_secret-looking")).isEqualTo("argos_e_****");
  }

  @Test
  @DisplayName(
      "T-SV-903 the install commands: host.sh and java.sh with --url and --code, --user for java,"
          + " the private CA variant with curl --cacert and --ca-file; URL checked (http only when"
          + " allowed), trailing slash removed; root and odd user names refused")
  void installCommands() {
    String code = "argos_e_" + "A".repeat(32);
    String url = InstallCommands.url("https://argos.example.com/", false);
    assertThat(url).isEqualTo("https://argos.example.com");
    assertThat(InstallCommands.command("host", url, code, null, false))
        .isEqualTo(
            "curl -fsSL https://argos.example.com/install/host.sh | sudo sh -s -- --url"
                + " https://argos.example.com --code "
                + code);
    assertThat(InstallCommands.command("host", url, code, "tomcat", true))
        .as("--user only for java")
        .isEqualTo(
            "curl -fsSL --cacert /path/to/argos-ca.pem https://argos.example.com/install/host.sh"
                + " | sudo sh -s -- --url https://argos.example.com --code "
                + code
                + " --ca-file /path/to/argos-ca.pem");
    assertThat(InstallCommands.command("java", url, code, "tomcat", false))
        .isEqualTo(
            "curl -fsSL https://argos.example.com/install/java.sh | sudo sh -s -- --url"
                + " https://argos.example.com --code "
                + code
                + " --user tomcat");
    assertThat(InstallCommands.command("java", url, code, null, true))
        .isEqualTo(
            "curl -fsSL --cacert /path/to/argos-ca.pem https://argos.example.com/install/java.sh"
                + " | sudo sh -s -- --url https://argos.example.com --code "
                + code
                + " --ca-file /path/to/argos-ca.pem");
    assertThat(InstallCommands.url("https://[2001:db8::1]:8443/argos", false))
        .isEqualTo("https://[2001:db8::1]:8443/argos");
    assertThat(InstallCommands.url("http://argos.local:8080", false)).isNull();
    assertThat(InstallCommands.url("http://argos.local:8080", true))
        .isEqualTo("http://argos.local:8080");
    for (String bad :
        new String[] {
          null,
          "",
          "argos.example.com",
          "ftp://argos",
          "https://argos.example.com/a b",
          "https://argos.example.com/$(id)",
          "https://argos.example.com/;reboot",
          "https://user@argos.example.com",
          "https://argos.example.com/?q=1",
          "https://argos.example.com/'x'"
        }) {
      assertThat(InstallCommands.url(bad, true)).as(String.valueOf(bad)).isNull();
    }
    assertThat(InstallCommands.validUser("tomcat")).isTrue();
    assertThat(InstallCommands.validUser("app_user-1")).isTrue();
    assertThat(InstallCommands.validUser("root")).isFalse();
    assertThat(InstallCommands.validUser("x;id")).isFalse();
    assertThat(InstallCommands.validUser("Tomcat")).isFalse();
    assertThat(InstallCommands.validUser(null)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-913 10 refusals within a minute block an address for 10 minutes; other addresses and"
          + " refusals spread over more than a minute are not blocked")
  void refusalCounter() {
    MutableClock clock = new MutableClock();
    EnrollmentFailureLimiter limiter = new EnrollmentFailureLimiter(clock);
    for (int i = 0; i < 9; i++) {
      assertThat(limiter.recordFailure("192.0.2.10")).isFalse();
    }
    assertThat(limiter.blockedForMs("192.0.2.10")).isZero();
    assertThat(limiter.recordFailure("192.0.2.10")).as("the 10th").isTrue();
    assertThat(limiter.blockedForMs("192.0.2.10")).isEqualTo(Duration.ofMinutes(10).toMillis());
    assertThat(limiter.blockedForMs("192.0.2.11")).as("another address").isZero();
    clock.advance(Duration.ofMinutes(9));
    assertThat(limiter.blockedForMs("192.0.2.10")).isEqualTo(Duration.ofMinutes(1).toMillis());
    clock.advance(Duration.ofMinutes(1));
    assertThat(limiter.blockedForMs("192.0.2.10")).as("after 10 minutes").isZero();
    for (int i = 0; i < 30; i++) {
      assertThat(limiter.recordFailure("192.0.2.12")).as("one every 7 s").isFalse();
      clock.advance(Duration.ofSeconds(7));
    }
  }

  /** A clock moved by the test. */
  static final class MutableClock extends Clock {
    private final AtomicLong millis =
        new AtomicLong(Instant.parse("2026-12-16T00:00:00Z").toEpochMilli());

    void advance(Duration d) {
      millis.addAndGet(d.toMillis());
    }

    @Override
    public long millis() {
      return millis.get();
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis());
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
