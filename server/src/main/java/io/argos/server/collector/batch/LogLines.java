/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.collector.batch;

import io.argos.proto.v1.KeyValue;
import io.argos.proto.v1.LogBatch;
import io.argos.proto.v1.LogRecord;
import io.argos.server.logs.api.LogLine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The decoding step of the gRPC log intake (ADR-0010 C-280 (10)): the records of a {@code LogBatch}
 * as transport-free {@link LogLine}s for the log component. Records with an unknown level were
 * removed before ({@link RequiredEnumFilter}) and are skipped here too; the limits were checked
 * ({@code LimitsChecker}).
 */
public final class LogLines {

  private LogLines() {}

  /** The lines of {@code batch}, in wire order. */
  public static List<LogLine> of(LogBatch batch) {
    List<LogLine> out = new ArrayList<>(batch.getRecordsCount());
    for (LogRecord r : batch.getRecordsList()) {
      LogLine.Level level =
          switch (r.getLevel()) {
            case LOG_LEVEL_ERROR -> LogLine.Level.ERROR;
            case LOG_LEVEL_WARN -> LogLine.Level.WARN;
            case LOG_LEVEL_INFO -> LogLine.Level.INFO;
            default -> null;
          };
      if (level == null) {
        continue;
      }
      long hi = 0;
      long lo = 0;
      byte[] trace = r.getTraceId().toByteArray();
      if (trace.length == 16) {
        for (int i = 0; i < 8; i++) {
          hi = (hi << 8) | (trace[i] & 0xFF);
          lo = (lo << 8) | (trace[8 + i] & 0xFF);
        }
      }
      Map<String, String> mdc = new LinkedHashMap<>();
      for (KeyValue kv : r.getMdcList()) {
        mdc.put(kv.getKey(), kv.getValue());
      }
      out.add(
          new LogLine(
              r.getTsMs(),
              level,
              r.getLogger(),
              r.getThread(),
              r.getMessage(),
              r.getTxId(),
              hi,
              lo,
              r.getSpanId(),
              r.getExceptionClass(),
              r.getStack(),
              r.getTruncated(),
              mdc));
    }
    return out;
  }
}
