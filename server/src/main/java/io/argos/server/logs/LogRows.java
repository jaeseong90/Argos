/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import io.argos.proto.ProtocolLimits;
import io.argos.server.ingest.TimestampGuard;
import io.argos.server.logs.api.LogLine;
import io.argos.server.logs.api.LogOrigin;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import java.util.Map;

/**
 * The {@code logs} row of a log line (V004 and V011, {@link Table#LOGS} column order; ADR-0010
 * C-280, ADR-0011 C-340): the D-15 timestamp guard with the origin's correction, the second masking
 * ({@link LogMasking} with the origin's IP mode) of message, stack, MDC and attribute values, the
 * trace id as 16 bytes (zero outside a transaction), the host entity, source and file of a host
 * agent line. Stateless.
 */
final class LogRows {

  private LogRows() {}

  /** The outcome of {@link #write}. */
  enum Outcome {
    /** The row was written. */
    WRITTEN,
    /** The line is older than the D-15 limit: no row. */
    REJECTED
  }

  /**
   * Appends the row of {@code line} to {@code out}.
   *
   * @return {@link Outcome#REJECTED} (nothing appended) for a line the guard rejects
   */
  static Outcome write(RowBinaryBuffer out, LogOrigin origin, LogLine line) {
    TimestampGuard.Result t =
        TimestampGuard.guard(
            line.tsMs(), origin.tsCorrectionMs(), origin.receivedAtMs(), TimestampGuard.GRID_MS);
    if (t.rejected()) {
      return Outcome.REJECTED;
    }
    out.i32(origin.appId());
    out.string(origin.env());
    out.i32(origin.instanceId());
    out.i64(t.tsMs());
    out.u8(line.level().enum8());
    out.string(line.logger());
    out.string(line.thread());
    out.string(LogMasking.mask(line.message(), origin.ipMode()));
    out.i64(line.txId());
    out.fixed(traceId(line), ProtocolLimits.TRACE_ID_BYTES);
    out.i64(line.spanId());
    out.string(line.exceptionClass());
    out.string(LogMasking.mask(line.stack(), origin.ipMode()));
    out.u8(line.truncated() ? 1 : 0);
    out.varint(line.mdc().size());
    for (Map.Entry<String, String> e : line.mdc().entrySet()) {
      out.string(e.getKey());
      out.string(LogMasking.mask(e.getValue(), origin.ipMode()));
    }
    out.u8(t.late() ? 1 : 0);
    out.i64(origin.entityId());
    out.string(line.source());
    out.string(line.file());
    out.varint(line.attributes().size());
    for (Map.Entry<String, String> e : line.attributes().entrySet()) {
      out.string(e.getKey());
      out.string(LogMasking.mask(e.getValue(), origin.ipMode()));
    }
    return Outcome.WRITTEN;
  }

  private static byte[] traceId(LogLine line) {
    if (line.traceIdHi() == 0 && line.traceIdLo() == 0) {
      return null;
    }
    byte[] bytes = new byte[ProtocolLimits.TRACE_ID_BYTES];
    for (int i = 0; i < 8; i++) {
      bytes[i] = (byte) (line.traceIdHi() >>> (56 - 8 * i));
      bytes[8 + i] = (byte) (line.traceIdLo() >>> (56 - 8 * i));
    }
    return bytes;
  }
}
