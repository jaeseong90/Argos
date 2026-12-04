/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.argos.agent.bootstrap.ArgosThread;
import io.argos.agent.core.config.AgentConfig;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * {@code HEAP_DUMP} (F-A39, ADR-0010 C-282 (3), SEC-94): a heap dump of the live objects, gzip
 * compressed and uploaded over {@code UploadArtifact}. Administrator only on the server, 30 minutes
 * of cooldown on both sides.
 *
 * <p>On {@code argos-command} this handler only checks, in this order, and answers at once:
 *
 * <ol>
 *   <li>{@code diagnostics.heap-dump.enabled} (local only, never remotely settable): otherwise
 *       {@code REJECTED} {@value #DISABLED_REASON};
 *   <li>a HotSpot JVM with {@code HotSpotDiagnosticMXBean}: otherwise {@code REJECTED} {@code
 *       unsupported};
 *   <li>a collector connection to upload to, and no heap dump of this agent still running ({@code
 *       busy});
 *   <li>the directory ({@code diagnostics.heap-dump.dir}, default {@code
 *       <java.io.tmpdir>/argos-heapdumps}; created 0700 on POSIX) with at least the used heap × 1.5
 *       of usable space: otherwise {@code REJECTED} {@code insufficient_space}.
 * </ol>
 *
 * The answer is JSON {@code {"state":"dumping", "heap_used_bytes", "usable_bytes",
 * "max_encoded_bytes", "max_rate_bytes_per_second", "keep_local"}}. The dump and the upload run on
 * a thread of their own ({@code argos-artifact}, {@link HeapDumpJob}), so commands keep running
 * meanwhile; the server follows the upload through the {@code UploadArtifact} call.
 */
final class HeapDumpCommand implements CommandHandler {
  static final String DISABLED_REASON =
      "heap dumps are off on this agent; enable diagnostics.heap-dump.enabled in the agent"
          + " configuration file";
  static final String NOT_HOTSPOT =
      "heap dumps need a HotSpot JVM (com.sun.management.HotSpotDiagnosticMXBean)";
  static final String NO_TRANSPORT = "no collector connection to upload a heap dump to";
  static final String RUNNING = "a heap dump of this agent is still being written or uploaded";

  /** Free space needed as a multiple of the used heap (C-282 (3)). */
  static final double SPACE_FACTOR = 1.5;

  /** The thread of the dump and the upload. */
  static final String THREAD_NAME = "argos-artifact";

  /** The default directory under {@code java.io.tmpdir}. */
  static final String DEFAULT_DIR = "argos-heapdumps";

  private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F-]{36}");

  /** The JVM side of the command (tests replace it). */
  interface Jvm {
    /** True for a HotSpot JVM whose {@code HotSpotDiagnosticMXBean} can dump the heap. */
    boolean hotSpot();

    long heapUsedBytes();

    /** Writes the live objects to {@code path} (which must not exist, ends with .hprof). */
    void dumpHeap(String path) throws IOException;
  }

  private final CommandEnv env;
  private final Jvm jvm;
  private final ThreadFactory threads;
  private final ArtifactStreamer.Pacer pacer;
  private final AtomicBoolean running = new AtomicBoolean();
  private long counter;

  HeapDumpCommand(CommandEnv env) {
    this(env, new PlatformJvm(), THREADS, ArtifactStreamer.SYSTEM);
  }

  HeapDumpCommand(CommandEnv env, Jvm jvm, ThreadFactory threads, ArtifactStreamer.Pacer pacer) {
    this.env = env;
    this.jvm = jvm;
    this.threads = threads;
    this.pacer = pacer;
  }

  @Override
  public CommandOutput run(Map<String, String> args) throws Exception {
    AgentConfig config = env.config();
    if (config == null) {
      config = AgentConfig.defaults();
    }
    if (!config.heapDumpEnabled()) {
      throw CommandRejectedException.disabled(DISABLED_REASON);
    }
    if (!jvm.hotSpot()) {
      throw CommandRejectedException.unsupported(NOT_HOTSPOT);
    }
    ArtifactUploader uploader = env.artifacts();
    if (uploader == null) {
      throw CommandRejectedException.unsupported(NO_TRANSPORT);
    }
    if (!running.compareAndSet(false, true)) {
      throw CommandRejectedException.busy(RUNNING);
    }
    boolean started = false;
    try {
      File dir = directory(config);
      prepare(dir);
      long used = Math.max(0L, jvm.heapUsedBytes());
      long usable = dir.getUsableSpace();
      long needed = (long) Math.ceil(used * SPACE_FACTOR);
      if (usable < needed) {
        throw CommandRejectedException.insufficientSpace(
            "the heap dump directory has "
                + usable
                + " usable bytes, a dump of "
                + used
                + " used heap bytes needs "
                + needed);
      }
      String id = fileId(args.get(COMMAND_ID_ARG));
      File file = new File(dir, "argos-heap-" + id + ".hprof");
      HeapDumpJob job =
          new HeapDumpJob(
              args.get(COMMAND_ID_ARG) == null ? "" : args.get(COMMAND_ID_ARG),
              file,
              jvm,
              uploader,
              new ArtifactStreamer(config.heapDumpMaxBytes(), config.heapDumpMaxRate(), pacer),
              config.heapDumpKeepLocal(),
              new Runnable() {
                @Override
                public void run() {
                  running.set(false);
                }
              });
      Thread thread = threads.newThread(job);
      thread.start();
      started = true;
      StringBuilder out = new StringBuilder(192);
      out.append("{\"state\":\"dumping\"");
      out.append(",\"heap_used_bytes\":").append(used);
      out.append(",\"usable_bytes\":").append(usable);
      out.append(",\"max_encoded_bytes\":").append(config.heapDumpMaxBytes());
      out.append(",\"max_rate_bytes_per_second\":").append(config.heapDumpMaxRate());
      out.append(",\"keep_local\":").append(config.heapDumpKeepLocal());
      out.append('}');
      return CommandOutput.json(out.toString().getBytes(StandardCharsets.UTF_8), false);
    } finally {
      if (!started) {
        running.set(false);
      }
    }
  }

  /** True while a dump or its upload runs (tests). */
  boolean running() {
    return running.get();
  }

  /** {@code diagnostics.heap-dump.dir}, or {@code <java.io.tmpdir>/argos-heapdumps}. */
  static File directory(AgentConfig config) {
    String configured = config.heapDumpDir();
    if (configured != null && !configured.trim().isEmpty()) {
      return new File(configured.trim());
    }
    return new File(System.getProperty("java.io.tmpdir", "."), DEFAULT_DIR);
  }

  /** Creates the directory; on POSIX file systems it is 0700 (owner only). */
  static void prepare(File dir) throws IOException {
    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
      throw new IOException("the heap dump directory could not be created");
    }
    restrict(dir.toPath(), "rwx------");
  }

  /** Owner-only permissions where the file system has POSIX permissions; nothing elsewhere. */
  static void restrict(Path path, String permissions) throws IOException {
    try {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
    } catch (UnsupportedOperationException e) {
      // Not a POSIX file system (Windows): the directory inherits the user profile's ACL.
    }
  }

  /** The command id as a file name part, or a local counter for a missing or odd value. */
  private String fileId(String commandId) {
    if (commandId != null && UUID_TEXT.matcher(commandId).matches()) {
      return commandId.toLowerCase(Locale.ROOT);
    }
    counter++;
    return "local-" + counter + "-" + System.currentTimeMillis();
  }

  private static final ThreadFactory THREADS =
      new ThreadFactory() {
        @Override
        public Thread newThread(Runnable task) {
          return new ArgosThread(task, THREAD_NAME);
        }
      };

  /** The running JVM through its platform MXBeans. */
  static final class PlatformJvm implements Jvm {
    @Override
    public boolean hotSpot() {
      String vm = System.getProperty("java.vm.name", "");
      if (vm.contains("J9")) {
        // OpenJ9 and IBM J9 have dump agents of their own and no HotSpot heap dump.
        return false;
      }
      try {
        return ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class) != null;
      } catch (RuntimeException | LinkageError e) {
        return false;
      }
    }

    @Override
    public long heapUsedBytes() {
      try {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
      } catch (RuntimeException e) {
        return 0L;
      }
    }

    @Override
    public void dumpHeap(String path) throws IOException {
      HotSpotDiagnosticMXBean bean =
          ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
      if (bean == null) {
        throw new IOException("no HotSpotDiagnosticMXBean");
      }
      bean.dumpHeap(path, true);
    }
  }
}
