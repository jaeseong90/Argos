/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * {@code HEAP_HISTOGRAM} (F-A17, ADR-0010 C-279 (5), 10 §12.1): the 100 classes with the most bytes
 * on the heap, from the HotSpot {@code DiagnosticCommand} MBean's {@code gcClassHistogram} ({@code
 * jcmd <pid> GC.class_histogram}). The JVM runs a full GC first (live objects only), which is why
 * the server keeps the command to administrators and both sides cool it down for 10 minutes.
 *
 * <p>The payload is JSON: {@code {"classes": [{"rank", "instances", "bytes", "name", "module"}],
 * "total_instances", "total_bytes", "total_classes", "shown", "full_gc": true}}; {@code module} is
 * the {@code (java.base@17)} part of JDK 9+ (null on JDK 8). Class names are code identifiers, not
 * collected application data; nothing is logged.
 *
 * <p>A JVM without the MBean or the operation (not HotSpot) is {@link CommandRejectedException
 * unsupported}. The platform MBean server is created on first use; it is touched only by this
 * command (an administrator's request at run time, never at agent start), when the application has
 * long initialized its logging.
 */
final class HeapHistogramCommand implements CommandHandler {
  /** Classes in the answer at most (C-279 (5)). */
  static final int MAX_CLASSES = 100;

  static final String MBEAN = "com.sun.management:type=DiagnosticCommand";
  static final String OPERATION = "gcClassHistogram";
  static final String NO_MBEAN = "the JVM has no HotSpot DiagnosticCommand GC.class_histogram";

  /** The histogram text of the JVM ({@code GC.class_histogram} output). */
  interface Source {
    String histogram() throws CommandRejectedException;
  }

  private final Source source;

  HeapHistogramCommand() {
    this(new DiagnosticCommandSource());
  }

  HeapHistogramCommand(Source source) {
    this.source = source;
  }

  @Override
  public CommandOutput run(Map<String, String> args) throws Exception {
    String text = source.histogram();
    if (text == null) {
      throw CommandRejectedException.unsupported(NO_MBEAN);
    }
    return CommandOutput.json(toJson(parse(text)).getBytes(StandardCharsets.UTF_8), false);
  }

  /** One row of the histogram. */
  static final class Row {
    final int rank;
    final long instances;
    final long bytes;
    final String name;
    final String module;

    Row(int rank, long instances, long bytes, String name, String module) {
      this.rank = rank;
      this.instances = instances;
      this.bytes = bytes;
      this.name = name;
      this.module = module;
    }
  }

  /** The parsed histogram: the first {@value #MAX_CLASSES} rows and the totals. */
  static final class Histogram {
    final List<Row> rows = new ArrayList<Row>();
    long totalInstances = -1;
    long totalBytes = -1;
    int totalClasses;
  }

  /**
   * Parses {@code GC.class_histogram} output (JDK 8: {@code " 1: 12 345 [B"}; JDK 9+: {@code " 1:
   * 12 345 [B (java.base@17)"}; the {@code Total} line). Rows past {@value #MAX_CLASSES} are only
   * counted; lines of another shape are skipped.
   */
  static Histogram parse(String text) {
    Histogram out = new Histogram();
    int at = 0;
    int length = text.length();
    while (at < length) {
      int end = text.indexOf('\n', at);
      if (end < 0) {
        end = length;
      }
      String line = text.substring(at, end).trim();
      at = end + 1;
      if (line.startsWith("Total")) {
        String[] parts = line.split("\\s+", 4);
        if (parts.length >= 3) {
          out.totalInstances = number(parts[1]);
          out.totalBytes = number(parts[2]);
        }
        continue;
      }
      int colon = line.indexOf(':');
      if (colon <= 0 || number(line.substring(0, colon)) < 0) {
        continue;
      }
      String[] parts = line.substring(colon + 1).trim().split("\\s+", 3);
      if (parts.length < 3) {
        continue;
      }
      long instances = number(parts[0]);
      long bytes = number(parts[1]);
      if (instances < 0 || bytes < 0) {
        continue;
      }
      out.totalClasses++;
      if (out.rows.size() >= MAX_CLASSES) {
        continue;
      }
      String name = parts[2].trim();
      String module = null;
      int open = name.lastIndexOf(" (");
      if (open > 0 && name.endsWith(")")) {
        module = name.substring(open + 2, name.length() - 1);
        name = name.substring(0, open).trim();
      }
      out.rows.add(new Row(out.rows.size() + 1, instances, bytes, name, module));
    }
    return out;
  }

  static String toJson(Histogram histogram) {
    StringBuilder out = new StringBuilder(64 + histogram.rows.size() * 96);
    out.append("{\"classes\":[");
    for (int i = 0; i < histogram.rows.size(); i++) {
      Row row = histogram.rows.get(i);
      if (i > 0) {
        out.append(',');
      }
      out.append("{\"rank\":").append(row.rank);
      out.append(",\"instances\":").append(row.instances);
      out.append(",\"bytes\":").append(row.bytes);
      out.append(",\"name\":");
      ThreadDumpJson.string(out, row.name);
      out.append(",\"module\":");
      ThreadDumpJson.string(out, row.module);
      out.append('}');
    }
    out.append("],\"total_instances\":").append(histogram.totalInstances);
    out.append(",\"total_bytes\":").append(histogram.totalBytes);
    out.append(",\"total_classes\":").append(histogram.totalClasses);
    out.append(",\"shown\":").append(histogram.rows.size());
    out.append(",\"full_gc\":true}");
    return out.toString();
  }

  private static long number(String text) {
    if (text.isEmpty() || text.length() > 18) {
      return -1;
    }
    long value = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return -1;
      }
      value = value * 10 + (c - '0');
    }
    return value;
  }

  /** The platform {@code DiagnosticCommand} MBean (HotSpot). */
  static final class DiagnosticCommandSource implements Source {
    @Override
    public String histogram() throws CommandRejectedException {
      MBeanServer server;
      ObjectName name;
      try {
        server = ManagementFactory.getPlatformMBeanServer();
        name = new ObjectName(MBEAN);
        if (!server.isRegistered(name) || !hasOperation(server, name)) {
          throw CommandRejectedException.unsupported(NO_MBEAN);
        }
      } catch (CommandRejectedException e) {
        throw e;
      } catch (Exception | LinkageError e) {
        throw CommandRejectedException.unsupported(NO_MBEAN);
      }
      try {
        Object result =
            server.invoke(
                name,
                OPERATION,
                new Object[] {new String[0]},
                new String[] {String[].class.getName()});
        return result instanceof String ? (String) result : null;
      } catch (Exception e) {
        throw new IllegalStateException(
            "GC.class_histogram failed (" + e.getClass().getSimpleName() + ")");
      }
    }

    private static boolean hasOperation(MBeanServer server, ObjectName name) throws Exception {
      for (MBeanOperationInfo op : server.getMBeanInfo(name).getOperations()) {
        if (OPERATION.equals(op.getName())) {
          return true;
        }
      }
      return false;
    }
  }
}
