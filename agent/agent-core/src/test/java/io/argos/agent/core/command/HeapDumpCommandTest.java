/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.config.ConfigKeys;
import io.argos.proto.v1.ArtifactChunk;
import io.argos.proto.v1.ArtifactEnd;
import io.argos.proto.v1.ArtifactKind;
import io.argos.proto.v1.Command;
import io.argos.proto.v1.CommandResult;
import io.argos.proto.v1.CommandStatus;
import io.argos.proto.v1.CommandType;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code HEAP_DUMP} on the agent (F-A39, ADR-0010 C-282 (3), SEC-94): off by default and refused
 * with the reason the screen shows, the HotSpot and free-space checks, the cooldown, and the job:
 * gzip in chunks of at most 1 MiB at the rate cap, the size cap, the trailer and the removal of the
 * local file.
 */
@Tag("req:F-A39")
@Tag("req:SEC-94")
class HeapDumpCommandTest {
  @TempDir Path temp;

  private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
  private final LongSupplier clock =
      new LongSupplier() {
        @Override
        public long getAsLong() {
          return nanos.get();
        }
      };

  // --- fakes -------------------------------------------------------------------------------------

  /** A JVM whose dump writes {@code content}. */
  static final class FakeJvm implements HeapDumpCommand.Jvm {
    boolean hotSpot = true;
    long used = 1024;
    byte[] content = "JAVA PROFILE 1.0.2\0fake".getBytes(StandardCharsets.ISO_8859_1);
    IOException failure;
    final List<String> dumped = new ArrayList<String>();

    @Override
    public boolean hotSpot() {
      return hotSpot;
    }

    @Override
    public long heapUsedBytes() {
      return used;
    }

    @Override
    public void dumpHeap(String path) throws IOException {
      dumped.add(path);
      if (failure != null) {
        throw failure;
      }
      try (OutputStream out = new FileOutputStream(path)) {
        out.write(content);
      }
    }
  }

  /** An upload that keeps every message (data also into {@code sink}) and answers as told. */
  static class FakeUpload implements ArtifactUploader.Upload {
    final List<ArtifactChunk> messages = new CopyOnWriteArrayList<ArtifactChunk>();
    final OutputStream sink;
    boolean halfClosed;
    String cancelled;
    ArtifactUploader.Outcome answer = new ArtifactUploader.Outcome(true, "OK", "", 0);

    FakeUpload(OutputStream sink) {
      this.sink = sink;
    }

    @Override
    public boolean awaitReady(long millis) {
      return true;
    }

    @Override
    public void send(ArtifactChunk chunk) {
      messages.add(chunk);
      if (chunk.hasData() && sink != null) {
        try {
          chunk.getData().getData().writeTo(sink);
        } catch (IOException e) {
          throw new IllegalStateException(e);
        }
      }
    }

    @Override
    public void halfClose() {
      halfClosed = true;
    }

    @Override
    public void cancel(String reason) {
      cancelled = reason;
    }

    @Override
    public ArtifactUploader.Outcome await(long millis) {
      return answer;
    }

    @Override
    public boolean ended() {
      return cancelled != null;
    }

    ArtifactChunk trailer() {
      ArtifactChunk last = messages.get(messages.size() - 1);
      assertThat(last.hasTrailer()).as("the last message is the trailer").isTrue();
      return last;
    }
  }

  /** Opens {@link FakeUpload}s. */
  static class FakeUploader implements ArtifactUploader {
    final List<FakeUpload> opened = new ArrayList<FakeUpload>();
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    @Override
    public Upload open() {
      FakeUpload upload = new FakeUpload(bytes);
      opened.add(upload);
      return upload;
    }
  }

  /** A pacer on a virtual clock: sleeping moves the clock. */
  static final class VirtualPacer implements ArtifactStreamer.Pacer {
    long now;
    long slept;

    @Override
    public long nanoTime() {
      return now;
    }

    @Override
    public void sleepNanos(long nanos) {
      slept += nanos;
      now += nanos;
    }
  }

  /** Runs the job on the calling thread when started (no real thread). */
  static final class InlineThreads implements ThreadFactory {
    final List<String> names = new ArrayList<String>();

    @Override
    public Thread newThread(final Runnable task) {
      return new Thread() {
        @Override
        public synchronized void start() {
          names.add(HeapDumpCommand.THREAD_NAME);
          task.run();
        }
      };
    }
  }

  private AgentConfig config(String... pairs) {
    Map<String, String> values = new HashMap<String, String>();
    values.put(ConfigKeys.HEAP_DUMP_DIR, temp.resolve("dumps").toString());
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      values.put(pairs[i], pairs[i + 1]);
    }
    return AgentConfig.of(values);
  }

  private static CommandEnv env(final AgentConfig config, ArtifactUploader uploader) {
    return CommandEnv.builder()
        .config(
            new Supplier<AgentConfig>() {
              @Override
              public AgentConfig get() {
                return config;
              }
            })
        .artifacts(uploader)
        .build();
  }

  private static Map<String, String> args(String commandId) {
    Map<String, String> args = new HashMap<String, String>();
    args.put(CommandHandler.COMMAND_ID_ARG, commandId);
    return args;
  }

  private static String json(CommandOutput output) {
    return new String(output.payload(), StandardCharsets.UTF_8);
  }

  private static byte[] gunzip(byte[] gz) throws IOException {
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      int n;
      while ((n = in.read(buffer)) > 0) {
        out.write(buffer, 0, n);
      }
      return out.toByteArray();
    }
  }

  // --- the command -------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-086a heap dumps are off by default: REJECTED with the reason naming"
          + " diagnostics.heap-dump.enabled, no dump, no cooldown started")
  void disabledByDefault() {
    assertThat(AgentConfig.defaults().heapDumpEnabled()).isFalse();
    FakeJvm jvm = new FakeJvm();
    FakeUploader uploader = new FakeUploader();
    HeapDumpCommand handler =
        new HeapDumpCommand(
            env(AgentConfig.defaults(), uploader), jvm, new InlineThreads(), new VirtualPacer());
    EnumMap<CommandType, CommandHandler> handlers =
        new EnumMap<CommandType, CommandHandler>(CommandType.class);
    handlers.put(CommandType.HEAP_DUMP, handler);
    CommandDispatcher dispatcher = new CommandDispatcher(handlers, null, null, clock, null);
    for (int i = 0; i < 2; i++) {
      DiagnosticCommandsTest.Sink sink = new DiagnosticCommandsTest.Sink();
      dispatcher.command(command(UUID.randomUUID().toString()), sink);
      dispatcher.runPending();
      CommandResult result = sink.only();
      assertThat(result.getStatus())
          .as("attempt %d, no cooldown", i)
          .isEqualTo(CommandStatus.REJECTED);
      assertThat(result.getError())
          .startsWith(CommandRejectedException.DISABLED + ": ")
          .contains("diagnostics.heap-dump.enabled");
    }
    assertThat(jvm.dumped).isEmpty();
    assertThat(uploader.opened).isEmpty();
  }

  @Test
  @DisplayName(
      "T-AG-086c a non-HotSpot JVM is REJECTED unsupported; too little free space (used heap x"
          + " 1.5) is REJECTED insufficient_space; nothing is dumped")
  void refusals() throws Exception {
    FakeJvm jvm = new FakeJvm();
    jvm.hotSpot = false;
    FakeUploader uploader = new FakeUploader();
    AgentConfig on = config(ConfigKeys.HEAP_DUMP_ENABLED, "true");
    HeapDumpCommand notHotSpot =
        new HeapDumpCommand(env(on, uploader), jvm, new InlineThreads(), new VirtualPacer());
    assertRejected(
        notHotSpot, CommandRejectedException.UNSUPPORTED + ": " + HeapDumpCommand.NOT_HOTSPOT);

    jvm.hotSpot = true;
    jvm.used = Long.MAX_VALUE / 4;
    HeapDumpCommand noSpace =
        new HeapDumpCommand(env(on, uploader), jvm, new InlineThreads(), new VirtualPacer());
    assertRejected(noSpace, CommandRejectedException.INSUFFICIENT_SPACE + ": ");
    assertThat(noSpace.running()).as("a refusal frees the slot").isFalse();

    HeapDumpCommand noTransport =
        new HeapDumpCommand(env(on, null), new FakeJvm(), new InlineThreads(), new VirtualPacer());
    assertRejected(noTransport, CommandRejectedException.UNSUPPORTED + ": ");
    assertThat(jvm.dumped).isEmpty();
    assertThat(uploader.opened).isEmpty();
  }

  private static void assertRejected(HeapDumpCommand handler, String prefix) {
    try {
      handler.run(args(UUID.randomUUID().toString()));
      throw new AssertionError("expected a rejection");
    } catch (CommandRejectedException e) {
      assertThat(e.getMessage()).startsWith(prefix);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  @Test
  @DisplayName("T-AG-086h HEAP_DUMP cools down 1,800 s on the agent and is installed")
  void cooldownAndInstalled() {
    Cooldown cooldown = new Cooldown(null);
    assertThat(cooldown.seconds(CommandType.HEAP_DUMP)).isEqualTo(1800);
    assertThat(cooldown.tryStart(CommandType.HEAP_DUMP, 0)).isTrue();
    assertThat(cooldown.tryStart(CommandType.HEAP_DUMP, 1_799_000_000_000L)).isFalse();
    assertThat(cooldown.tryStart(CommandType.HEAP_DUMP, 1_800_000_000_000L)).isTrue();
    assertThat(Handlers.create(CommandEnv.builder().build())).containsKey(CommandType.HEAP_DUMP);
  }

  @Test
  @DisplayName(
      "T-AG-086g enabled: OK at once with state dumping, the job dumps into the 0700 directory,"
          + " uploads header, gzip data and a COMPLETE trailer, then deletes the local file")
  void uploadsAndDeletes() throws Exception {
    FakeJvm jvm = new FakeJvm();
    FakeUploader uploader = new FakeUploader();
    InlineThreads threads = new InlineThreads();
    String id = UUID.randomUUID().toString();
    HeapDumpCommand handler =
        new HeapDumpCommand(
            env(config(ConfigKeys.HEAP_DUMP_ENABLED, "true"), uploader),
            jvm,
            threads,
            new VirtualPacer());
    CommandOutput output = handler.run(args(id));
    assertThat(json(output)).startsWith("{\"state\":\"dumping\"").contains("\"keep_local\":false");
    assertThat(threads.names).containsExactly("argos-artifact");
    assertThat(jvm.dumped).hasSize(1);
    File file = new File(jvm.dumped.get(0));
    assertThat(file.getName()).isEqualTo("argos-heap-" + id + ".hprof");
    assertThat(file.getParentFile()).isEqualTo(temp.resolve("dumps").toFile());
    if (Files.getFileStore(temp).supportsFileAttributeView("posix")) {
      assertThat(
              java.nio.file.attribute.PosixFilePermissions.toString(
                  Files.getPosixFilePermissions(file.getParentFile().toPath())))
          .isEqualTo("rwx------");
    }
    FakeUpload upload = uploader.opened.get(0);
    ArtifactChunk header = upload.messages.get(0);
    assertThat(header.getHeader().getCommandId()).isEqualTo(id);
    assertThat(header.getHeader().getKind()).isEqualTo(ArtifactKind.ARTIFACT_KIND_HEAP_DUMP);
    assertThat(header.getHeader().getContentEncoding()).isEqualTo("gzip");
    assertThat(header.getHeader().getSourceBytes()).isEqualTo(jvm.content.length);
    ArtifactChunk trailer = upload.trailer();
    assertThat(trailer.getTrailer().getEnd()).isEqualTo(ArtifactEnd.ARTIFACT_END_COMPLETE);
    assertThat(trailer.getTrailer().getLocalPath()).isEmpty();
    byte[] gz = uploader.bytes.toByteArray();
    assertThat(trailer.getTrailer().getEncodedBytes()).isEqualTo(gz.length);
    assertThat(trailer.getTrailer().getSha256().toByteArray())
        .isEqualTo(MessageDigest.getInstance("SHA-256").digest(gz));
    assertThat(gunzip(gz)).isEqualTo(jvm.content);
    assertThat(upload.halfClosed).isTrue();
    assertThat(file).as("deleted after the acknowledged upload").doesNotExist();
    assertThat(handler.running()).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-086g keep-local keeps the file and names it in the trailer; a refused upload and a"
          + " failed dump delete it (FAILED trailer)")
  void keepLocalAndFailures() throws Exception {
    FakeJvm jvm = new FakeJvm();
    FakeUploader uploader = new FakeUploader();
    HeapDumpCommand keep =
        new HeapDumpCommand(
            env(
                config(
                    ConfigKeys.HEAP_DUMP_ENABLED, "true", ConfigKeys.HEAP_DUMP_KEEP_LOCAL, "true"),
                uploader),
            jvm,
            new InlineThreads(),
            new VirtualPacer());
    keep.run(args(UUID.randomUUID().toString()));
    File kept = new File(jvm.dumped.get(0));
    assertThat(kept).exists();
    assertThat(uploader.opened.get(0).trailer().getTrailer().getLocalPath())
        .isEqualTo(kept.getAbsolutePath());

    FakeUploader refusing =
        new FakeUploader() {
          @Override
          public Upload open() {
            FakeUpload upload = (FakeUpload) super.open();
            upload.answer =
                new ArtifactUploader.Outcome(false, "RESOURCE_EXHAUSTED", "storage full", 0);
            return upload;
          }
        };
    FakeJvm second = new FakeJvm();
    new HeapDumpCommand(
            env(config(ConfigKeys.HEAP_DUMP_ENABLED, "true"), refusing),
            second,
            new InlineThreads(),
            new VirtualPacer())
        .run(args(UUID.randomUUID().toString()));
    assertThat(new File(second.dumped.get(0))).as("refused: deleted, no resume").doesNotExist();

    FakeJvm broken = new FakeJvm();
    broken.failure = new IOException("disk full");
    FakeUploader failing = new FakeUploader();
    new HeapDumpCommand(
            env(config(ConfigKeys.HEAP_DUMP_ENABLED, "true"), failing),
            broken,
            new InlineThreads(),
            new VirtualPacer())
        .run(args(UUID.randomUUID().toString()));
    ArtifactChunk failed = failing.opened.get(0).trailer();
    assertThat(failed.getTrailer().getEnd()).isEqualTo(ArtifactEnd.ARTIFACT_END_FAILED);
    assertThat(failed.getTrailer().getDetail()).contains("could not be written");
    assertThat(new File(broken.dumped.get(0))).doesNotExist();
  }

  @Test
  @DisplayName(
      "T-AG-086g a dump whose compressed size passes max-bytes is not uploaded: TOO_LARGE with the"
          + " local path, nothing beyond the cap sent, the file stays on the host")
  void tooLarge() throws Exception {
    FakeJvm jvm = new FakeJvm();
    jvm.content = random(3 * (1 << 20) + 17, 7);
    FakeUploader uploader = new FakeUploader();
    new HeapDumpCommand(
            env(
                config(ConfigKeys.HEAP_DUMP_ENABLED, "true", ConfigKeys.HEAP_DUMP_MAX_BYTES, "2MB"),
                uploader),
            jvm,
            new InlineThreads(),
            new VirtualPacer())
        .run(args(UUID.randomUUID().toString()));
    FakeUpload upload = uploader.opened.get(0);
    ArtifactChunk trailer = upload.trailer();
    assertThat(trailer.getTrailer().getEnd()).isEqualTo(ArtifactEnd.ARTIFACT_END_TOO_LARGE);
    File file = new File(jvm.dumped.get(0));
    assertThat(trailer.getTrailer().getLocalPath()).isEqualTo(file.getAbsolutePath());
    assertThat(uploader.bytes.size()).isLessThanOrEqualTo(2 << 20);
    assertThat(trailer.getTrailer().getEncodedBytes()).isEqualTo(uploader.bytes.size());
    assertThat(file).exists();
  }

  // --- the streamer ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-AG-086e gzip in data messages of at most 1 MiB with progress offsets; the rate cap paces"
          + " the sends (8 MiB/s: 4.5 MiB take at least 0.5 s after the first chunk)")
  void chunkingAndRate() throws Exception {
    byte[] source = random((9 << 19) + 5, 11);
    FakeUpload upload = new FakeUpload(new ByteArrayOutputStream());
    VirtualPacer pacer = new VirtualPacer();
    ArtifactStreamer.Result result =
        new ArtifactStreamer(Long.MAX_VALUE, 8L << 20, pacer)
            .stream(new ByteArrayInputStream(source), upload);
    assertThat(result.end).isEqualTo(ArtifactEnd.ARTIFACT_END_COMPLETE);
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    long lastOffset = 0;
    for (ArtifactChunk chunk : upload.messages) {
      assertThat(chunk.hasData()).isTrue();
      assertThat(chunk.getData().getData().size()).isBetween(1, ArtifactStreamer.CHUNK_BYTES);
      assertThat(chunk.getData().getSourceOffset()).isGreaterThanOrEqualTo(lastOffset);
      lastOffset = chunk.getData().getSourceOffset();
      chunk.getData().getData().writeTo(all);
    }
    assertThat(lastOffset).isEqualTo(source.length);
    assertThat(upload.messages.size()).isGreaterThanOrEqualTo(5);
    byte[] gz = all.toByteArray();
    assertThat(result.encodedBytes).isEqualTo(gz.length);
    assertThat(result.sha256).isEqualTo(MessageDigest.getInstance("SHA-256").digest(gz));
    assertThat(gunzip(gz)).isEqualTo(source);
    // Every byte after the first chunk waits for its turn at 8 MiB/s.
    long lastChunk = upload.messages.get(upload.messages.size() - 1).getData().getData().size();
    long paced = (long) ((gz.length - lastChunk) * 1e9 / (8L << 20));
    assertThat(pacer.slept).isBetween(paced - 1_000_000L, paced + 1_000_000L);
    assertThat(pacer.slept).isGreaterThanOrEqualTo(500_000_000L);
  }

  @Test
  @DisplayName(
      "T-AG-086e a call that stops taking data ends the upload with a stall, not an endless wait")
  void stall() throws Exception {
    FakeUpload stuck =
        new FakeUpload(null) {
          @Override
          public boolean awaitReady(long millis) {
            return false;
          }
        };
    try {
      new ArtifactStreamer(Long.MAX_VALUE, 8L << 20, new VirtualPacer())
          .stream(new ByteArrayInputStream(random(2 << 20, 3)), stuck);
      throw new AssertionError("expected a stall");
    } catch (ArtifactStreamer.StalledException expected) {
      assertThat(stuck.messages).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "T-AG-086i a real HotSpot heap dump of this JVM: the uploaded gzip starts with the HPROF"
          + " header JAVA PROFILE and the local file is gone")
  void realHotSpotDump() throws Exception {
    HeapDumpCommand.PlatformJvm platform = new HeapDumpCommand.PlatformJvm();
    assumeTrue(platform.hotSpot(), "a HotSpot JVM");
    final File received = temp.resolve("received.hprof.gz").toFile();
    final OutputStream out = new FileOutputStream(received);
    ArtifactUploader uploader =
        new ArtifactUploader() {
          @Override
          public Upload open() {
            return new FakeUpload(out);
          }
        };
    HeapDumpCommand handler =
        new HeapDumpCommand(
            env(config(ConfigKeys.HEAP_DUMP_ENABLED, "true"), uploader),
            platform,
            new InlineThreads(),
            ArtifactStreamer.SYSTEM);
    String id = UUID.randomUUID().toString();
    handler.run(args(id));
    out.close();
    byte[] head = new byte[18];
    try (InputStream in = new GZIPInputStream(Files.newInputStream(received.toPath()))) {
      int n = 0;
      while (n < head.length) {
        int r = in.read(head, n, head.length - n);
        if (r < 0) {
          break;
        }
        n += r;
      }
    }
    assertThat(new String(head, StandardCharsets.ISO_8859_1)).isEqualTo("JAVA PROFILE 1.0.2");
    assertThat(temp.resolve("dumps").resolve("argos-heap-" + id + ".hprof")).doesNotExist();
  }

  private static byte[] random(int size, long seed) {
    byte[] bytes = new byte[size];
    new Random(seed).nextBytes(bytes);
    return bytes;
  }

  private static Command command(String id) {
    return Command.newBuilder()
        .setCommandId(id)
        .setType(CommandType.HEAP_DUMP)
        .setTtlS(600)
        .putAllArgs(Collections.<String, String>emptyMap())
        .build();
  }
}
