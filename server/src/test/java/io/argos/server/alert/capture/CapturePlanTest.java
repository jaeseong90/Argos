/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.capture;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.capture.CapturePlan.Candidate;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The evidence capture rules (ADR-0010 C-285 (6)): the instances picked, the server-wide budget of
 * 20 per 10 minutes and the skip reasons of refused commands.
 */
@Tag("req:F-A12")
class CapturePlanTest {

  @Test
  @DisplayName(
      "T-SV-083b an instance rule captures its own live instance (none when it is gone); an"
          + " application rule the 3 live instances with the most active transactions")
  void pick() {
    List<Candidate> live =
        List.of(
            new Candidate(1, "a", 5),
            new Candidate(2, "b", 50),
            new Candidate(3, "c", -1),
            new Candidate(4, "d", 50),
            new Candidate(5, "e", 7));
    assertThat(CapturePlan.pick(live, 3)).extracting(Candidate::instanceId).containsExactly(3);
    assertThat(CapturePlan.pick(live, 9)).isEmpty();
    assertThat(CapturePlan.pick(live, null))
        .extracting(Candidate::instanceId)
        .containsExactly(2, 4, 5);
    assertThat(CapturePlan.pick(List.of(), null)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-083b the server-wide budget: 20 commands per sliding 10 minutes, a refused command"
          + " gives its slot back")
  void budget() {
    CapturePlan.Budget b = new CapturePlan.Budget();
    long t = 1_000_000L;
    for (int i = 0; i < CapturePlan.SERVER_CAP; i++) {
      assertThat(b.take(t + i)).isTrue();
    }
    assertThat(b.take(t + 100)).isFalse();
    b.giveBack();
    assertThat(b.take(t + 101)).isTrue();
    assertThat(b.take(t + CapturePlan.BUDGET_WINDOW_MS - 1)).isFalse();
    assertThat(b.take(t + CapturePlan.BUDGET_WINDOW_MS)).as("the first slot freed").isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-083b skip reasons of the command path's refusals: cooldown, rate_limited, in_flight,"
          + " instance_offline, secret_unavailable, error")
  void reasons() {
    assertThat(
            FireCaptureService.reason(
                new ApiException(ErrorCode.RATE_LIMITED).detail("type", "cooldown")))
        .isEqualTo("cooldown");
    assertThat(FireCaptureService.reason(new ApiException(ErrorCode.RATE_LIMITED)))
        .isEqualTo("rate_limited");
    assertThat(FireCaptureService.reason(new ApiException(ErrorCode.INVALID_STATE)))
        .isEqualTo("in_flight");
    assertThat(FireCaptureService.reason(new ApiException(ErrorCode.INSTANCE_OFFLINE)))
        .isEqualTo("instance_offline");
    assertThat(FireCaptureService.reason(new ApiException(ErrorCode.SECRET_UNAVAILABLE)))
        .isEqualTo("secret_unavailable");
    assertThat(FireCaptureService.reason(new ApiException(ErrorCode.INTERNAL))).isEqualTo("error");
  }
}
