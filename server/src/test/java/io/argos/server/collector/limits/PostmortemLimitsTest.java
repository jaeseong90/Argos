/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.collector.limits;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.BatchHeader;
import io.argos.proto.v1.CrashReport;
import io.argos.proto.v1.GcEvent;
import io.argos.proto.v1.GcPoolUsage;
import io.argos.proto.v1.MetricBatch;
import io.grpc.Status;
import java.util.Collections;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The second check of GC events and crash reports (ADR-0010 C-282 (1), (2), SEC-11). */
@Tag("req:F-A38")
@Tag("req:SEC-11")
class PostmortemLimitsTest {

  private static final int INSTANCE = 7;
  private static final LimitsChecker CHECKER = new LimitsChecker(CollectorLimits.defaults());

  private static BatchHeader header() {
    return BatchHeader.newBuilder().setInstanceId(INSTANCE).setAgentEpoch(1).setSeq(1).build();
  }

  private static GcEvent.Builder event() {
    return GcEvent.newBuilder()
        .setStartMs(1)
        .setDurationMs(5)
        .setCollector("G1 Young Generation")
        .setGc("g1")
        .setGcType("young")
        .setPause(true)
        .setAction("end of minor GC")
        .setCause("G1 Evacuation Pause")
        .addPools(GcPoolUsage.newBuilder().setName("G1 Eden Space").setBeforeBytes(2));
  }

  private static MetricBatch batch(int events, GcEvent e) {
    return MetricBatch.newBuilder()
        .setHeader(header())
        .addAllGcEvents(Collections.nCopies(events, e))
        .build();
  }

  @Test
  @DisplayName(
      "T-SV-068a GC events: 1,000 a batch and 4 pools pass, more is RESOURCE_EXHAUSTED; names"
          + " over 64 B and a cause over 128 B refuse the batch")
  void gcEvents() {
    assertThat(CHECKER.check(batch(ProtocolLimits.MAX_GC_EVENTS_PER_BATCH, event().build()), 7))
        .isNull();
    Violation many =
        CHECKER.check(batch(ProtocolLimits.MAX_GC_EVENTS_PER_BATCH + 1, event().build()), 7);
    assertThat(many).isNotNull();
    assertThat(many.code()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(many.reason()).isEqualTo(Violation.BATCH_ITEMS);
    GcEvent.Builder pools = event();
    for (int i = 0; i < 4; i++) {
      pools.addPools(GcPoolUsage.newBuilder().setName("p" + i));
    }
    Violation fivePools = CHECKER.check(batch(1, pools.build()), INSTANCE);
    assertThat(fivePools).isNotNull();
    assertThat(fivePools.reason()).isEqualTo(Violation.REPEATED_LENGTH);
    Violation collector =
        CHECKER.check(batch(1, event().setCollector("c".repeat(65)).build()), INSTANCE);
    assertThat(collector).isNotNull();
    assertThat(collector.reason()).isEqualTo(Violation.STRING_LENGTH);
    assertThat(CHECKER.check(batch(1, event().setCause("c".repeat(128)).build()), INSTANCE))
        .isNull();
    assertThat(CHECKER.check(batch(1, event().setCause("c".repeat(129)).build()), INSTANCE))
        .isNotNull();
    Violation pool =
        CHECKER.check(
            batch(
                1,
                event()
                    .clearPools()
                    .addPools(GcPoolUsage.newBuilder().setName("p".repeat(65)))
                    .build()),
            INSTANCE);
    assertThat(pool).isNotNull();
  }

  @Test
  @DisplayName(
      "T-SV-068b crash reports: body 256 KiB, summary 1 KiB, file name 256 B without a directory")
  void crashReports() {
    CrashReport ok =
        CrashReport.newBuilder()
            .setFileName("hs_err_pid4242.log")
            .setSummary("s".repeat(ProtocolLimits.MAX_CRASH_SUMMARY_BYTES))
            .setBody("b".repeat(ProtocolLimits.MAX_CRASH_BODY_BYTES))
            .build();
    assertThat(CHECKER.check(ok)).isNull();
    assertThat(CHECKER.check(ok.toBuilder().setBody("b".repeat(256 * 1024 + 1)).build()).reason())
        .isEqualTo(Violation.STRING_LENGTH);
    assertThat(CHECKER.check(ok.toBuilder().setSummary("s".repeat(1025)).build())).isNotNull();
    assertThat(CHECKER.check(ok.toBuilder().setFileName("f".repeat(257)).build())).isNotNull();
    for (String name : new String[] {"", "../hs_err_pid1.log", "C:\\tmp\\hs_err_pid1.log"}) {
      Violation v = CHECKER.check(ok.toBuilder().setFileName(name).build());
      assertThat(v).as(name).isNotNull();
      assertThat(v.code()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
  }
}
