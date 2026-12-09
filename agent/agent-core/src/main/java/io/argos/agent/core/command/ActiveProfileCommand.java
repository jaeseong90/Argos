/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.ProfileSteps;
import io.argos.agent.core.trace.StepBuffer;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import io.argos.agent.core.trace.TxIdGenerator;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * {@code ACTIVE_PROFILE} (JENNIFER P0 (5), C-319, 10 §20.2, 11 §8.2, DSN-10-25): the steps a
 * transaction that still runs has recorded so far, as an approximate copy taken on {@code
 * argos-command} while application threads keep writing ({@link ProfileSteps#live}). One argument,
 * {@code tx_id} (unsigned decimal).
 *
 * <p>Result ({@code application/json}): {@code {"tx_id":"…","captured_at_ms":…,"elapsed_ms":…,
 * "approximate":true,"total_steps":n,"summarized":bool,"truncated":bool,"steps":[…]}}, each step
 * {@code {"seq","parent_seq","type","start_offset_us","elapsed_us","fetch_us","running","name_id",
 * "target_id","rows","status","failure","error","detail","batch_size","repeat_count"}} with the
 * meaning of {@code ProfileStep} (seq from 1, root {@code parent_seq} 0, {@code elapsed_us} of an
 * SQL step includes its fetch time like the profile the transaction sends at its end). A step still
 * open is {@code "running":true} with the time elapsed so far. Names and targets are dictionary ids
 * (as decimal strings, unsigned 64 bits) that the server resolves; {@code detail} is the step
 * detail already rendered for the capture modes in force (the same text the profile will carry). In
 * the summary mode the aggregate entries are not read from this thread: {@code summarized} only
 * says that steps past {@code max-steps} were folded into it. The payload stays within {@value
 * #MAX_BYTES} bytes; steps past it are left out with {@code truncated}.
 *
 * <p>Failures: a malformed or missing argument fails with {@value #INVALID_ARGUMENTS}; a
 * transaction this agent made that is no longer running with {@value #NOT_ACTIVE} (its finished
 * profile comes the usual way); any other id with {@value #NOT_FOUND}. Ids are told apart by the
 * node bits and the time prefix of {@code tx_id} (10 §9.5): no list of ended transactions is kept
 * on an application path.
 */
final class ActiveProfileCommand implements CommandHandler {
  static final String TX_ID = "tx_id";
  static final String INVALID_ARGUMENTS = "invalid arguments";
  static final String NOT_ACTIVE = "not_active";
  static final String NOT_FOUND = "not_found";

  /** Result cap (11 §8.2 "결과 ≤ 1 MiB"). */
  static final int MAX_BYTES = 1024 * 1024;

  /** Cap of one step detail in the result (the 4 KiB step detail cap of 10 §3). */
  static final int MAX_DETAIL_BYTES = StepBuffer.DETAIL_MAX_CHARS;

  /** Room kept for the closing of the JSON document. */
  private static final int TAIL_BYTES = 64;

  private final CommandEnv env;
  private final LongSupplier nanoClock;
  private final LongSupplier wallClock;

  ActiveProfileCommand(CommandEnv env) {
    this(env, System::nanoTime, System::currentTimeMillis);
  }

  ActiveProfileCommand(CommandEnv env, LongSupplier nanoClock, LongSupplier wallClock) {
    this.env = env;
    this.nanoClock = nanoClock;
    this.wallClock = wallClock;
  }

  @Override
  public CommandOutput run(Map<String, String> args) throws Exception {
    String text = args == null ? null : args.get(TX_ID);
    if (text == null) {
      throw new IllegalArgumentException(INVALID_ARGUMENTS);
    }
    long txId = ThreadStackCommand.parse(text);
    TraceRuntime runtime = env.runtime();
    TraceContext context = runtime == null ? null : runtime.activeRegistry().find(txId);
    StepBuffer steps = null;
    if (context != null && !context.isEnded() && context.coreRef instanceof Transaction) {
      steps = ((Transaction) context.coreRef).steps();
    }
    if (steps == null || context.isEnded()) {
      throw new IllegalStateException(ours(runtime, txId) ? NOT_ACTIVE : NOT_FOUND);
    }
    long nowNanos = nanoClock.getAsLong();
    ProfileSteps copy = ProfileSteps.live(steps);
    return CommandOutput.json(encode(context, steps, copy, nowNanos), false);
  }

  /**
   * True when {@code txId} is an id this agent made (its node bits are the generator's and its time
   * prefix lies between the JVM start and now): such a transaction ended.
   */
  private boolean ours(TraceRuntime runtime, long txId) {
    TracerImpl tracer = runtime == null ? null : runtime.tracerImpl();
    TxIdGenerator ids = tracer == null ? null : tracer.txIds();
    if (ids == null || TxIdGenerator.nodeOf(txId) != ids.nodeId()) {
      return false;
    }
    long startedMs = TxIdGenerator.epochMillisOf(txId);
    long jvmStartMs;
    try {
      jvmStartMs = ManagementFactory.getRuntimeMXBean().getStartTime();
    } catch (RuntimeException e) {
      jvmStartMs = 0L;
    }
    return startedMs >= jvmStartMs - 1000L && startedMs <= wallClock.getAsLong() + 1000L;
  }

  private byte[] encode(TraceContext context, StepBuffer buffer, ProfileSteps copy, long nowNanos) {
    long base = context.startNanos;
    StringBuilder out = new StringBuilder(256 + 200 * copy.size());
    out.append("{\"tx_id\":\"").append(Long.toUnsignedString(context.txId)).append('"');
    out.append(",\"captured_at_ms\":").append(wallClock.getAsLong());
    out.append(",\"elapsed_ms\":").append(Math.max(0L, nowNanos - base) / 1_000_000L);
    out.append(",\"approximate\":true");
    out.append(",\"total_steps\":").append(Math.max(copy.totalSteps(), copy.recordedSteps()));
    out.append(",\"summarized\":").append(buffer.summarized());
    int head = out.length();
    out.append(",\"steps\":[");
    int bytes = utf8Length(out, 0);
    boolean truncated = false;
    StringBuilder step = new StringBuilder(256);
    for (int i = 0; i < copy.size(); i++) {
      step.setLength(0);
      step(step, copy, i, base, nowNanos);
      int size = utf8Length(step, 0) + 1;
      if (bytes + size + TAIL_BYTES > MAX_BYTES) {
        truncated = true;
        break;
      }
      if (i > 0) {
        out.append(',');
      }
      out.append(step);
      bytes += size;
    }
    out.append("]}");
    out.insert(head, ",\"truncated\":" + truncated);
    return out.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void step(StringBuilder out, ProfileSteps copy, int i, long base, long nowNanos) {
    long startOffset = Math.max(0L, copy.startOffsetNanos(i));
    long elapsed = copy.elapsedNanos(i);
    boolean running = elapsed < 0;
    if (running) {
      elapsed = Math.max(0L, nowNanos - base - startOffset);
    }
    long fetch = Math.max(0L, copy.fetchNanos(i));
    int type = copy.type(i);
    out.append("{\"seq\":").append(i + 1);
    out.append(",\"parent_seq\":").append(Math.max(0, copy.parent(i) + 1));
    out.append(",\"type\":\"").append(StepType.name(type)).append('"');
    out.append(",\"start_offset_us\":").append(startOffset / 1000L);
    out.append(",\"elapsed_us\":").append((elapsed + (running ? 0L : fetch)) / 1000L);
    out.append(",\"fetch_us\":").append(fetch / 1000L);
    out.append(",\"running\":").append(running);
    out.append(",\"name_id\":\"").append(Long.toUnsignedString(copy.nameId(i))).append('"');
    out.append(",\"target_id\":\"").append(Long.toUnsignedString(copy.targetId(i))).append('"');
    out.append(",\"rows\":").append(Math.max(0L, copy.rows(i)));
    out.append(",\"status\":").append(Math.max(0, copy.status(i)));
    out.append(",\"failure\":").append(copy.failure(i));
    out.append(",\"error\":").append(copy.error(i));
    out.append(",\"detail\":");
    String detail = copy.detail(i);
    ThreadDumpJson.string(out, detail == null ? null : cut(detail, MAX_DETAIL_BYTES));
    out.append(",\"batch_size\":").append(Math.max(0, copy.batchSize(i)));
    out.append(",\"repeat_count\":").append(Math.max(1, copy.repeatCount(i)));
    out.append('}');
  }

  /** {@code value} cut to whole characters within {@code maxBytes} UTF-8 bytes. */
  static String cut(String value, int maxBytes) {
    if (value.length() * 3 <= maxBytes) {
      return value;
    }
    int bytes = 0;
    int i = 0;
    while (i < value.length()) {
      int cp = value.codePointAt(i);
      int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
      if (bytes + size > maxBytes) {
        break;
      }
      bytes += size;
      i += Character.charCount(cp);
    }
    return value.substring(0, i);
  }

  /** UTF-8 length of {@code text} from {@code from} (escaped JSON: no lone surrogates). */
  static int utf8Length(CharSequence text, int from) {
    int bytes = 0;
    for (int i = from; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x80) {
        bytes++;
      } else if (c < 0x800) {
        bytes += 2;
      } else if (Character.isHighSurrogate(c)) {
        bytes += 4;
        i++;
      } else {
        bytes += 3;
      }
    }
    return bytes;
  }
}
