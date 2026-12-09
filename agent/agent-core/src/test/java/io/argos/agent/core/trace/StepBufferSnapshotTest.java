/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.trace;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.StepType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-118 (ADR-0011 C-319, 10 §20.2, U-23): the approximate copy of a step buffer taken on another
 * thread ({@link ProfileSteps#live}) while one application thread keeps recording and the buffer
 * grows through its chunks (64, 128, ... 1,000 slots). Every step a copy holds must be one the
 * writer recorded, field by field (no torn step), the copy must hold a gap-free prefix of the
 * recorded steps (growth never loses the front part), and a closed step's elapsed time must be the
 * writer's.
 */
@Tag("req:C-319")
@Tag("req:F-U04")
class StepBufferSnapshotTest {
  private static final int MAX_STEPS = 1000;
  private static final int ROUNDS = 40;
  private static final long BASE = 1_000_000_000L;

  /** The deterministic fields of step {@code seq} (distinct names: nothing folds). */
  private static int type(int seq) {
    return seq % 3 == 0 ? StepType.SQL : seq % 3 == 1 ? StepType.HTTP : StepType.METHOD;
  }

  private static long name(int seq) {
    return 1_000_003L * (seq + 1);
  }

  private static long target(int seq) {
    return 7_919L * (seq + 1) + 1;
  }

  private static long start(int seq) {
    return BASE + 10_000L * seq;
  }

  private static long end(int seq) {
    return start(seq) + 3_000L + seq;
  }

  @Test
  @DisplayName(
      "T-AG-118 a writer records 1,000 steps (chunks grow) while a reader copies again and again:"
          + " every copied step equals the written one, the copy is a gap-free prefix, closed"
          + " steps carry the written elapsed time, open ones read as running")
  void concurrentCopies() throws Exception {
    for (int round = 0; round < ROUNDS; round++) {
      final StepBuffer buffer = new StepBuffer(BASE, MAX_STEPS);
      final AtomicBoolean done = new AtomicBoolean();
      final CountDownLatch go = new CountDownLatch(1);
      final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
      Thread writer =
          new Thread(
              () -> {
                try {
                  go.await();
                  for (int seq = 0; seq < MAX_STEPS; seq++) {
                    int got = buffer.start(type(seq), name(seq), target(seq), start(seq), -1, null);
                    if (got != seq) {
                      throw new AssertionError("seq " + got + " for " + seq);
                    }
                    if (seq % 2 == 0) {
                      buffer.end(seq, 200 + seq % 7, seq % 5 == 0, seq, end(seq));
                    }
                  }
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                } finally {
                  done.set(true);
                }
              },
              "step-writer");
      writer.start();
      go.countDown();
      int copies = 0;
      int lastSize = 0;
      while (!done.get() || copies < 3) {
        ProfileSteps copy = ProfileSteps.live(buffer);
        check(copy);
        assertThat(copy.size())
            .as("a later copy never holds fewer steps (round %d)", round)
            .isGreaterThanOrEqualTo(lastSize);
        lastSize = copy.size();
        copies++;
      }
      writer.join(TimeUnit.SECONDS.toMillis(30));
      assertThat(failure.get()).isNull();
      ProfileSteps last = ProfileSteps.live(buffer);
      check(last);
      assertThat(last.size()).isEqualTo(MAX_STEPS);
      assertThat(copies).isGreaterThanOrEqualTo(3);
    }
  }

  private static void check(ProfileSteps copy) {
    List<String> problems = new ArrayList<String>();
    for (int i = 0; i < copy.size(); i++) {
      // Nothing folds (distinct names), so index i is sequence number i: a gap-free prefix.
      int seq = i;
      if (copy.type(i) != type(seq)
          || copy.nameId(i) != name(seq)
          || copy.targetId(i) != target(seq)
          || copy.startOffsetNanos(i) != start(seq) - BASE
          || copy.parent(i) != -1
          || copy.repeatCount(i) != 1) {
        problems.add("torn or out-of-order step " + i);
        continue;
      }
      long elapsed = copy.elapsedNanos(i);
      if (elapsed >= 0) {
        if (seq % 2 != 0) {
          problems.add("step " + i + " was never closed but reads closed");
        } else if (elapsed != end(seq) - start(seq)
            || copy.status(i) != 200 + seq % 7
            || copy.error(i) != (seq % 5 == 0)) {
          problems.add("closed step " + i + " has fields of another write");
        }
      }
    }
    assertThat(problems).isEmpty();
    assertThat(copy.summarySize()).as("the summary is never read from another thread").isZero();
  }

  @Test
  @DisplayName(
      "T-AG-118 summary mode: the live copy says summarized (truncated) and reads no summary entry")
  void summaryNotRead() {
    StepBuffer buffer = new StepBuffer(BASE, 4);
    for (int seq = 0; seq < 10; seq++) {
      int got = buffer.start(StepType.SQL, 42L, 7L, start(seq), -1, null);
      buffer.end(got, 0, false, 0, end(seq));
    }
    assertThat(buffer.summarized()).isTrue();
    ProfileSteps live = ProfileSteps.live(buffer);
    assertThat(live.truncated()).isTrue();
    assertThat(live.summarySize()).isZero();
    assertThat(live.summaryOverflow()).isZero();
    assertThat(live.totalSteps()).isEqualTo(10);
    ProfileSteps sealed = ProfileSteps.of(buffer);
    assertThat(sealed.summarySize()).as("the sealed path still reads it").isEqualTo(1);
  }
}
