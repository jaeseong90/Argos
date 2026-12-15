/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.rpc.RetryInfo;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The limits of the host agent's OTLP logs intake (ADR-0011 C-340, C-339 (3)). */
@Tag("req:C-340")
class HostLogIntakeTest {

  private static final long T0 = 1_797_000_000_000L;

  @Test
  @DisplayName(
      "T-SV-763: a log budget holds a minute of lines and bytes per second, refills at that rate,"
          + " takes all or nothing, is per key, gives back what a refused request took, and says"
          + " which requests can never fit")
  void budget() {
    LogBudget<UUID> b = new LogBudget<>(100, 1_000, 10);
    UUID a = UUID.randomUUID();
    UUID c = UUID.randomUUID();
    assertThat(b.take(a, 6_000, 60_000, T0)).isTrue();
    assertThat(b.take(a, 1, 1, T0)).isFalse();
    // another key has its own buckets; bytes short refuses even with lines left
    assertThat(b.take(c, 1, 60_000, T0)).isTrue();
    assertThat(b.take(c, 1, 1, T0)).isFalse();
    // 10 s later: 1,000 lines and 10,000 bytes back
    assertThat(b.take(a, 1_000, 10_001, T0 + 10_000)).isFalse();
    assertThat(b.take(a, 1_001, 10_000, T0 + 10_000)).isFalse();
    assertThat(b.take(a, 1_000, 10_000, T0 + 10_000)).isTrue();
    b.giveBack(a, 1_000, 10_000);
    assertThat(b.take(a, 1_000, 10_000, T0 + 10_000)).isTrue();
    // never more than a minute's worth
    assertThat(b.take(a, 6_001, 1, T0 + 3_600_000)).isFalse();
    assertThat(b.take(a, 6_000, 60_000, T0 + 3_600_000)).isTrue();
    assertThat(b.everFits(6_000, 60_000)).isTrue();
    assertThat(b.everFits(6_001, 1)).isFalse();
    assertThat(b.everFits(1, 60_001)).isFalse();
    assertThatThrownBy(() -> new LogBudget<String>(0, 1, 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName(
      "T-SV-764: a budget or queue refusal is RESOURCE_EXHAUSTED with a RetryInfo delay (the"
          + " collector retries and keeps the lines in its disk queue); an oversized request is"
          + " RESOURCE_EXHAUSTED without one (not retried)")
  void refusals() {
    HostLogIntake.Refused retry =
        HostLogIntake.retry("host_log_token_rate", "budget", Duration.ofSeconds(5));
    assertThat(retry.exception.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(retry.retryable()).isTrue();
    com.google.rpc.Status status = StatusProto.fromThrowable(retry.exception);
    assertThat(status).isNotNull();
    RetryInfo info = null;
    for (com.google.protobuf.Any d : status.getDetailsList()) {
      if (d.is(RetryInfo.class)) {
        try {
          info = d.unpack(RetryInfo.class);
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
          throw new AssertionError(e);
        }
      }
    }
    assertThat(info).isNotNull();
    assertThat(info.getRetryDelay().getSeconds()).isEqualTo(5);
    assertThat(retry.reason).isEqualTo("host_log_token_rate");

    HostLogIntake.Refused permanent = HostLogIntake.permanent("host_log_records", "too many");
    assertThat(permanent.exception.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(permanent.retryable()).isFalse();
    assertThat(HostLogIntake.MAX_LOG_RECORDS).isEqualTo(10_000);
  }
}
