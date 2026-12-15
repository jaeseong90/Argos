/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.Profile;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository.SyncRow;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The shared contract of the settings endpoints (docs/27 section 3.3.11, ADR-0011 C-342 (3)) on the
 * server side: the body, the ETag, If-None-Match, the status report, the sync state, the policy
 * summary and the outdated flag.
 */
class HostSettingsContractTest {

  private static final UUID ID = UUID.fromString("0d5b4b5e-6c0e-4a43-9a51-6a1e7f1b2c3d");
  private static final Instant T = Instant.parse("2026-12-14T00:00:00Z");

  private static Profile profile(int version, String options) {
    return new Profile(ID, "Web", "", options, version, false, T, null, null, T);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName(
      "T-SV-775: the settings body is '# argos-host-settings 1', '# profile', '# version', then"
          + " the normalised option lines; the ETag is \"<profile id>-<version>\"; If-None-Match"
          + " matches the tag, a weak tag, a list or *")
  void bodyAndEtag() {
    Profile p = profile(3, "--env prod\n--top-processes 20\n");
    assertThat(HostSettingsService.body(p))
        .isEqualTo(
            "# argos-host-settings 1\n# profile Web\n# version 3\n--env prod\n--top-processes 20\n");
    String etag = HostSettingsService.etag(p);
    assertThat(etag).isEqualTo("\"" + ID + "-3\"");
    assertThat(HostSettingsService.matches(etag, etag)).isTrue();
    assertThat(HostSettingsService.matches("W/" + etag, etag)).isTrue();
    assertThat(HostSettingsService.matches("\"x-1\", " + etag, etag)).isTrue();
    assertThat(HostSettingsService.matches("*", etag)).isTrue();
    assertThat(HostSettingsService.matches("\"" + ID + "-2\"", etag)).isFalse();
    assertThat(HostSettingsService.matches(ID + "-3", etag)).isFalse();
    // The body keeps the contract's limits: no tab, CR or NUL, lines of at most 1024 bytes.
    String body =
        HostSettingsService.body(
            profile(
                1,
                HostSettingsOptions.parse(
                        "--log /var/log/" + "a".repeat(200) + ".log\n--process java=^java.*$")
                    .normalized()));
    for (String line : body.split("\n", -1)) {
      assertThat(line.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1024);
      assertThat(line).doesNotContain("\t").doesNotContain("\r").doesNotContain("\0");
    }
  }

  @Test
  @DisplayName(
      "T-SV-776: the status report is parsed by the contract: host normalised, version 0 or a"
          + " number, state applied|rejected|unchanged, a rejection keeps at most 500 characters"
          + " of reason, unknown keys ignored, a bad field is a 400 naming it")
  void statusReport() {
    HostSettingsService.StatusReport r =
        HostSettingsService.StatusReport.parse(
            bytes(
                "host Web-01.Example.\nversion 4\nstate rejected\nreason "
                    + "x".repeat(600)
                    + "\nagent 0.166.0\nsync 0.2.0\nmode remote\n"
                    + "policy logs=on,log_roots=/var/log:/opt,journald=on,process=on,"
                    + "http_check=on,custom_metrics=off,caps=full\nos Amazon Linux 2023\n"
                    + "future value\n"));
    assertThat(r.host()).isEqualTo("web-01.example");
    assertThat(r.version()).isEqualTo(4);
    assertThat(r.state()).isEqualTo("rejected");
    assertThat(r.reason()).hasSize(500);
    assertThat(r.agent()).isEqualTo("0.166.0");
    assertThat(r.mode()).isEqualTo("remote");
    assertThat(r.os()).isEqualTo("Amazon Linux 2023");
    HostSettingsService.StatusReport applied =
        HostSettingsService.StatusReport.parse(
            bytes("host a\r\nversion 0\r\nstate applied\r\nreason ignored\r\n"));
    assertThat(applied.reason()).isNull();
    assertThat(applied.version()).isZero();
    assertThat(
            HostSettingsService.StatusReport.parse(bytes("host a\nversion 2\nstate rejected\n"))
                .reason())
        .isEqualTo("no reason given");
    assertBad(null, "body");
    assertBad("", "body");
    assertBad("version 1\nstate applied\n", "host");
    assertBad("host a\nversion -1\nstate applied\n", "version");
    assertBad("host a\nversion 1234567890\nstate applied\n", "version");
    assertBad("host a\nversion 1\nstate done\n", "state");
    assertBad("host a\nversion 1\nstate applied\nagent 1 2\n", "agent");
    assertBad("host a\nversion 1\nstate applied\nmode both\n", "mode");
    assertBad("host a\nversion 1\nstate applied\npolicy " + "x".repeat(501) + "\n", "policy");
    assertBad("host a\nversion 1\nstate applied\nos a\u0001b\n", "body");
    assertBad("host a\n" + "x y\n".repeat(60), "body");
    assertBad("host " + "a".repeat(9000), "body");
  }

  private static void assertBad(@Nullable String body, String field) {
    assertThatThrownBy(
            () -> HostSettingsService.StatusReport.parse(body == null ? null : bytes(body)))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).details())
                    .as(body)
                    .extracting(ErrorBody.Detail::field)
                    .contains(field));
  }

  private static SyncRow row(
      @Nullable Instant lastStatus,
      @Nullable UUID applied,
      int appliedVersion,
      String state,
      @Nullable UUID rejected,
      @Nullable Integer rejectedVersion) {
    return new SyncRow(
        1L,
        "a",
        null,
        null,
        null,
        applied,
        appliedVersion,
        state,
        null,
        rejected,
        rejectedVersion,
        null,
        lastStatus,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-777: the sync state against the desired profile: never without a report, applied at"
          + " the desired version, rejected when the host refused that version, else pending")
  void syncState() {
    Profile desired = profile(5, "");
    assertThat(HostSettingsService.state(desired, null)).isEqualTo("never");
    assertThat(HostSettingsService.state(desired, row(null, null, 0, "never", null, null)))
        .isEqualTo("never");
    assertThat(HostSettingsService.state(desired, row(T, ID, 5, "applied", null, null)))
        .isEqualTo("applied");
    assertThat(HostSettingsService.state(desired, row(T, ID, 4, "applied", null, null)))
        .isEqualTo("pending");
    assertThat(HostSettingsService.state(desired, row(T, ID, 4, "rejected", ID, 5)))
        .isEqualTo("rejected");
    // A rejection of an older version does not count for the new one.
    assertThat(HostSettingsService.state(desired, row(T, ID, 3, "rejected", ID, 4)))
        .isEqualTo("pending");
    // The same version number of another profile is not the desired one.
    assertThat(
            HostSettingsService.state(desired, row(T, UUID.randomUUID(), 5, "applied", null, null)))
        .isEqualTo("pending");
  }

  private static SyncRow offered(UUID offeredProfile, int offeredVersion, int appliedVersion) {
    return new SyncRow(
        1L,
        "a",
        null,
        offeredProfile,
        offeredVersion,
        ID,
        appliedVersion,
        "applied",
        null,
        null,
        null,
        T,
        T,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-789: a rejected report names the version the host keeps running (argos-host-agent-sync"
          + " sends 'version <applied>', 0 = none); the server records the refusal against the"
          + " version it offered last, so the host shows rejected for the desired version")
  void rejectedReportNamesRunningVersion() {
    UUID other = UUID.fromString("7a1c1d2e-3f40-4a5b-8c6d-7e8f90a1b2c3");
    // The host runs version 2, was offered version 3 and refused it: 'version 2 state rejected'.
    HostSettingsService.Refused r = HostSettingsService.refused(offered(ID, 3, 2), ID, 2);
    assertThat(r.profileId()).isEqualTo(ID);
    assertThat(r.version()).isEqualTo(3);
    assertThat(HostSettingsService.state(profile(3, ""), row(T, ID, 2, "rejected", ID, 3)))
        .isEqualTo("rejected");
    // A host that fell back to the installation's defaults reports version 0.
    assertThat(HostSettingsService.refused(offered(other, 7, 2), null, 0))
        .isEqualTo(new HostSettingsService.Refused(other, 7));
    // A report naming the offered version itself gives the same version.
    assertThat(HostSettingsService.refused(offered(ID, 3, 2), ID, 3))
        .isEqualTo(new HostSettingsService.Refused(ID, 3));
    // Without an offer on record the report's own profile and version are kept.
    assertThat(HostSettingsService.refused(null, ID, 4))
        .isEqualTo(new HostSettingsService.Refused(ID, 4));
    assertThat(HostSettingsService.refused(row(T, ID, 4, "applied", null, null), other, 5))
        .isEqualTo(new HostSettingsService.Refused(other, 5));
  }

  @Test
  @DisplayName(
      "T-SV-778: the policy summary becomes keys and values (a list value continues over commas),"
          + " and a collector version older than the pinned one is outdated (dotted numbers, v"
          + " and suffixes ignored, unknown forms null)")
  void policyAndOutdated() {
    Map<String, String> p =
        HostSettingsService.policy(
            "logs=on,log_roots=/var/log,/opt,journald=off,process=on,http_check=on,"
                + "custom_metrics=off,caps=full");
    assertThat(p)
        .containsEntry("logs", "on")
        .containsEntry("log_roots", "/var/log,/opt")
        .containsEntry("journald", "off")
        .containsEntry("caps", "full")
        .hasSize(7);
    assertThat(HostSettingsService.policy(null)).isEmpty();
    assertThat(HostSettingsService.policy("garbage")).isEmpty();
    String pinned = HostAgentConfigRenderer.COLLECTOR_VERSION;
    assertThat(HostSettingsService.outdated(pinned)).isFalse();
    assertThat(HostSettingsService.outdated("v" + pinned)).isFalse();
    assertThat(HostSettingsService.outdated("0.100.0")).isTrue();
    assertThat(HostSettingsService.outdated("0.99.9-rc1")).isTrue();
    assertThat(HostSettingsService.outdated("1.0.0")).isFalse();
    assertThat(HostSettingsService.outdated("0.200")).isFalse();
    assertThat(HostSettingsService.outdated(null)).isNull();
    assertThat(HostSettingsService.outdated("dev")).isNull();
  }
}
