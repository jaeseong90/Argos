/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import com.google.protobuf.ByteString;
import io.argos.agent.core.log.AgentLogger;
import io.argos.proto.v1.ArtifactChunk;
import io.argos.proto.v1.ArtifactEnd;
import io.argos.proto.v1.ArtifactHeader;
import io.argos.proto.v1.ArtifactKind;
import io.argos.proto.v1.ArtifactTrailer;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * The work of one {@code HEAP_DUMP} on {@code argos-artifact} (ADR-0010 C-282 (3)): the dump
 * ({@code dumpHeap(live=true)}: the JVM pauses for its length), the file made owner-only, then one
 * {@code UploadArtifact} call: header, gzip data ({@link ArtifactStreamer}: 1 MiB messages, rate
 * cap, flow control, size cap), trailer, the server's answer.
 *
 * <ul>
 *   <li>Complete and acknowledged: the local file is deleted unless {@code keep-local}.
 *   <li>Too large ({@code diagnostics.heap-dump.max-bytes}): the trailer {@code TOO_LARGE} names
 *       the file, which stays on this host for the operator.
 *   <li>A dump, read or upload failure: the trailer {@code FAILED} (when a call is open) with a
 *       constant reason; the file is deleted unless {@code keep-local} (there is no resume: the
 *       administrator asks again, and a heap dump must not linger on disk).
 * </ul>
 *
 * Logs one INFO line per outcome with sizes and times only (never a path, never content).
 */
final class HeapDumpJob implements Runnable {
  /** How long the server's answer is awaited after the trailer. */
  static final long ANSWER_WAIT_MILLIS = TimeUnit.MINUTES.toMillis(2);

  private final String commandId;
  private final File file;
  private final HeapDumpCommand.Jvm jvm;
  private final ArtifactUploader uploader;
  private final ArtifactStreamer streamer;
  private final boolean keepLocal;
  private final Runnable done;

  HeapDumpJob(
      String commandId,
      File file,
      HeapDumpCommand.Jvm jvm,
      ArtifactUploader uploader,
      ArtifactStreamer streamer,
      boolean keepLocal,
      Runnable done) {
    this.commandId = commandId;
    this.file = file;
    this.jvm = jvm;
    this.uploader = uploader;
    this.streamer = streamer;
    this.keepLocal = keepLocal;
    this.done = done;
  }

  @Override
  public void run() {
    try {
      work();
    } catch (Throwable t) {
      AgentLogger.warn("heap dump failed: {}", t.getClass().getName());
      deleteUnlessKept();
    } finally {
      done.run();
    }
  }

  private void work() throws InterruptedException {
    long start = System.nanoTime();
    try {
      jvm.dumpHeap(file.getAbsolutePath());
      HeapDumpCommand.restrict(file.toPath(), "rw-------");
    } catch (Exception | LinkageError e) {
      AgentLogger.warn("heap dump could not be written: {}", e.getClass().getName());
      deleteUnlessKept();
      reportFailure(0L, "the heap dump could not be written: " + e.getClass().getSimpleName());
      return;
    }
    long dumpMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    long sourceBytes = file.length();
    AgentLogger.info("heap dump written: {} bytes in {} ms", sourceBytes, dumpMs);
    ArtifactUploader.Upload upload = uploader.open();
    if (upload == null) {
      AgentLogger.warn("heap dump not uploaded: no session to the collector");
      deleteUnlessKept();
      return;
    }
    upload.send(header(sourceBytes));
    long uploadStart = System.nanoTime();
    ArtifactStreamer.Result result;
    InputStream in = null;
    try {
      in = new BufferedInputStream(new FileInputStream(file), ArtifactStreamer.READ_BYTES);
      result = streamer.stream(in, upload);
    } catch (ArtifactStreamer.StalledException stalled) {
      upload.cancel("stalled");
      AgentLogger.warn("heap dump upload stopped: the collector did not take the data");
      deleteUnlessKept();
      return;
    } catch (IOException e) {
      sendTrailer(
          upload,
          ArtifactTrailer.newBuilder()
              .setEnd(ArtifactEnd.ARTIFACT_END_FAILED)
              .setDetail("the heap dump file could not be read: " + e.getClass().getSimpleName()));
      AgentLogger.warn("heap dump upload failed: {}", e.getClass().getName());
      deleteUnlessKept();
      return;
    } finally {
      close(in);
    }
    if (result.end == ArtifactEnd.ARTIFACT_END_TOO_LARGE) {
      sendTrailer(
          upload,
          ArtifactTrailer.newBuilder()
              .setEnd(ArtifactEnd.ARTIFACT_END_TOO_LARGE)
              .setEncodedBytes(result.encodedBytes)
              .setLocalPath(file.getAbsolutePath()));
      ArtifactUploader.Outcome answer = upload.await(ANSWER_WAIT_MILLIS);
      AgentLogger.warn(
          "heap dump not uploaded: more than {} compressed bytes; the file stays on this host"
              + " ({})",
          result.encodedBytes,
          answer != null && answer.ok() ? "reported" : "not reported");
      return;
    }
    ArtifactTrailer.Builder trailer =
        ArtifactTrailer.newBuilder()
            .setEnd(ArtifactEnd.ARTIFACT_END_COMPLETE)
            .setEncodedBytes(result.encodedBytes)
            .setSha256(ByteString.copyFrom(result.sha256));
    if (keepLocal) {
      trailer.setLocalPath(file.getAbsolutePath());
    }
    sendTrailer(upload, trailer);
    ArtifactUploader.Outcome answer = upload.await(ANSWER_WAIT_MILLIS);
    long uploadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - uploadStart);
    if (answer != null && answer.ok()) {
      AgentLogger.info(
          "heap dump uploaded: {} compressed bytes of {} in {} ms",
          result.encodedBytes,
          result.sourceBytes,
          uploadMs);
    } else {
      if (answer == null) {
        upload.cancel("no answer");
      }
      AgentLogger.warn(
          "heap dump upload failed: the collector answered {}",
          answer == null ? "nothing" : answer.code());
    }
    deleteUnlessKept();
  }

  /** A failure before any data: one call with the header and a FAILED trailer, when possible. */
  private void reportFailure(long sourceBytes, String detail) throws InterruptedException {
    ArtifactUploader.Upload upload = uploader.open();
    if (upload == null) {
      return;
    }
    upload.send(header(sourceBytes));
    sendTrailer(
        upload,
        ArtifactTrailer.newBuilder()
            .setEnd(ArtifactEnd.ARTIFACT_END_FAILED)
            .setDetail(CommandDispatcher.failureText(detail)));
    upload.await(ANSWER_WAIT_MILLIS);
  }

  private ArtifactChunk header(long sourceBytes) {
    return ArtifactChunk.newBuilder()
        .setHeader(
            ArtifactHeader.newBuilder()
                .setCommandId(commandId)
                .setKind(ArtifactKind.ARTIFACT_KIND_HEAP_DUMP)
                .setContentEncoding("gzip")
                .setSourceBytes(sourceBytes)
                .setFileName(file.getName()))
        .build();
  }

  private static void sendTrailer(ArtifactUploader.Upload upload, ArtifactTrailer.Builder trailer)
      throws InterruptedException {
    if (upload.ended()) {
      return;
    }
    upload.awaitReady(ArtifactStreamer.READY_WAIT_MILLIS);
    upload.send(ArtifactChunk.newBuilder().setTrailer(trailer).build());
    upload.halfClose();
  }

  private void deleteUnlessKept() {
    if (keepLocal) {
      return;
    }
    if (file.exists() && !file.delete()) {
      AgentLogger.warn("heap dump file could not be deleted: {}", file);
    }
  }

  private static void close(InputStream in) {
    if (in == null) {
      return;
    }
    try {
      in.close();
    } catch (IOException ignored) {
      // nothing left to do with a file that was read
    }
  }
}
