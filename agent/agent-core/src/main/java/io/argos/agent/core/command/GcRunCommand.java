/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * {@code GC_RUN} (F-A17, ADR-0010 C-279 (5), 10 §12.1): one explicit garbage collection ({@code
 * MemoryMXBean.gc()}, the same as {@code System.gc()}) on {@code argos-command}. Administrator only
 * on the server, 10 minutes of cooldown on both sides.
 *
 * <p>The payload is JSON: {@code {"heap_used_before_bytes", "heap_used_after_bytes",
 * "heap_freed_bytes", "duration_ms", "collections"}} ({@code collections}: the increase of the
 * collection counts of every collector MXBean, -1 when the JVM counts none). A JVM started with
 * {@code -XX:+DisableExplicitGC} would ignore the call: the command is {@link
 * CommandRejectedException unsupported} then. With {@code -XX:+ExplicitGCInvokesConcurrent} the
 * call starts a concurrent cycle and the heap after it may not have shrunk yet.
 */
final class GcRunCommand implements CommandHandler {
  static final String DISABLED = "explicit GC is disabled in this JVM (-XX:+DisableExplicitGC)";

  /** The JVM side of the command (tests replace it). */
  interface Jvm {
    /** True when explicit GC calls are ignored ({@code -XX:+DisableExplicitGC}). */
    boolean explicitGcDisabled();

    long heapUsedBytes();

    /** The sum of every collector's collection count, -1 when none counts. */
    long collections();

    void gc();
  }

  private final Jvm jvm;

  GcRunCommand() {
    this(new PlatformJvm());
  }

  GcRunCommand(Jvm jvm) {
    this.jvm = jvm;
  }

  @Override
  public CommandOutput run(Map<String, String> args) throws Exception {
    if (jvm.explicitGcDisabled()) {
      throw CommandRejectedException.unsupported(DISABLED);
    }
    long before = jvm.heapUsedBytes();
    long collectionsBefore = jvm.collections();
    long start = System.nanoTime();
    jvm.gc();
    long ms = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - start));
    long after = jvm.heapUsedBytes();
    long collectionsAfter = jvm.collections();
    long collections =
        collectionsBefore < 0 || collectionsAfter < 0
            ? -1
            : Math.max(0L, collectionsAfter - collectionsBefore);
    StringBuilder out = new StringBuilder(160);
    out.append("{\"heap_used_before_bytes\":").append(before);
    out.append(",\"heap_used_after_bytes\":").append(after);
    out.append(",\"heap_freed_bytes\":")
        .append(before < 0 || after < 0 ? -1 : Math.max(0L, before - after));
    out.append(",\"duration_ms\":").append(ms);
    out.append(",\"collections\":").append(collections);
    out.append('}');
    return CommandOutput.json(out.toString().getBytes(StandardCharsets.UTF_8), false);
  }

  /** The running JVM through its platform MXBeans (no MBean server). */
  static final class PlatformJvm implements Jvm {
    @Override
    public boolean explicitGcDisabled() {
      try {
        HotSpotDiagnosticMXBean hotspot =
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        if (hotspot == null) {
          return false;
        }
        VMOption option = hotspot.getVMOption("DisableExplicitGC");
        return option != null && "true".equalsIgnoreCase(option.getValue());
      } catch (RuntimeException | LinkageError e) {
        // Not HotSpot, or no such option: an explicit GC is honoured.
        return false;
      }
    }

    @Override
    public long heapUsedBytes() {
      try {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        return memory.getHeapMemoryUsage().getUsed();
      } catch (RuntimeException e) {
        return -1;
      }
    }

    @Override
    public long collections() {
      long total = -1;
      try {
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
          long count = gc.getCollectionCount();
          if (count >= 0) {
            total = (total < 0 ? 0 : total) + count;
          }
        }
      } catch (RuntimeException e) {
        return -1;
      }
      return total;
    }

    @Override
    public void gc() {
      ManagementFactory.getMemoryMXBean().gc();
    }
  }
}
