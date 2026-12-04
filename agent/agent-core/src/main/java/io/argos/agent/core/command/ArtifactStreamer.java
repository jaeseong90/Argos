/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.ArtifactChunk;
import io.argos.proto.v1.ArtifactData;
import io.argos.proto.v1.ArtifactEnd;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Sends one file as the data of an {@code UploadArtifact} call (ADR-0010 C-282 (3)): gzip while
 * reading ({@link Deflater#BEST_SPEED}), {@code ArtifactData} messages of at most {@value
 * #CHUNK_BYTES} encoded bytes, never more than {@code maxRate} encoded bytes per second on average
 * (one chunk of burst), each message only once the call is ready (gRPC flow control), and never
 * more than {@code maxEncodedBytes} in total: the message that would pass the cap is not sent and
 * the result is {@link ArtifactEnd#ARTIFACT_END_TOO_LARGE}. The SHA-256 of the encoded bytes goes
 * into the trailer.
 *
 * <p>Memory: one chunk buffer, the read buffer and gzip's own buffers (about 1.2 MiB). Runs on the
 * heap dump job's thread; sleeping and waiting there is its pacing.
 */
final class ArtifactStreamer {
  /** Encoded bytes of one {@code ArtifactData} at most (11 §4 cap of the message: 1 MiB). */
  static final int CHUNK_BYTES = 1 << 20;

  /** Source bytes read at a time. */
  static final int READ_BYTES = 64 << 10;

  /**
   * Source bytes after which a smaller chunk is sent anyway, so that progress moves even when the
   * source compresses very well.
   */
  static final long PROGRESS_SOURCE_BYTES = 32L << 20;

  /** How long a call may stay not ready before the upload gives up. */
  static final long READY_WAIT_MILLIS = 60_000;

  /** The clock and the sleep of the pacing (tests replace both). */
  interface Pacer {
    long nanoTime();

    void sleepNanos(long nanos) throws InterruptedException;
  }

  /** The system clock and {@link Thread#sleep}. */
  static final Pacer SYSTEM =
      new Pacer() {
        @Override
        public long nanoTime() {
          return System.nanoTime();
        }

        @Override
        public void sleepNanos(long nanos) throws InterruptedException {
          if (nanos > 0) {
            Thread.sleep(nanos / 1_000_000L, (int) (nanos % 1_000_000L));
          }
        }
      };

  /** The call stopped taking messages or ended before the data was sent. */
  static final class StalledException extends IOException {
    private static final long serialVersionUID = 1L;

    StalledException(String message) {
      super(message);
    }
  }

  /** The encoded data passed {@code maxEncodedBytes}. */
  private static final class TooLargeSignal extends IOException {
    private static final long serialVersionUID = 1L;

    TooLargeSignal() {
      super("too large", null);
    }
  }

  /** What was sent. */
  static final class Result {
    final ArtifactEnd end;
    final long encodedBytes;
    final byte[] sha256;
    final long sourceBytes;

    Result(ArtifactEnd end, long encodedBytes, byte[] sha256, long sourceBytes) {
      this.end = end;
      this.encodedBytes = encodedBytes;
      this.sha256 = sha256;
      this.sourceBytes = sourceBytes;
    }
  }

  private final long maxEncodedBytes;
  private final long maxRate;
  private final Pacer pacer;

  /**
   * @param maxEncodedBytes encoded bytes sent at most ({@code diagnostics.heap-dump.max-bytes})
   * @param maxRate encoded bytes per second ({@code diagnostics.heap-dump.max-rate}), at least 1
   * @param pacer the clock and sleep
   */
  ArtifactStreamer(long maxEncodedBytes, long maxRate, Pacer pacer) {
    this.maxEncodedBytes = maxEncodedBytes;
    this.maxRate = Math.max(1L, maxRate);
    this.pacer = pacer;
  }

  /**
   * Sends {@code source} gzip-compressed as data messages of {@code upload}. The caller sends the
   * header before and the trailer after.
   *
   * @return {@link ArtifactEnd#ARTIFACT_END_COMPLETE} with the SHA-256 and the encoded size, or
   *     {@link ArtifactEnd#ARTIFACT_END_TOO_LARGE} with the bytes sent before the cap
   * @throws StalledException the call was not ready for {@value #READY_WAIT_MILLIS} ms or ended
   * @throws IOException the source could not be read
   */
  Result stream(InputStream source, ArtifactUploader.Upload upload)
      throws IOException, InterruptedException {
    MessageDigest digest = sha256();
    ChunkSink sink = new ChunkSink(upload, digest);
    byte[] buffer = new byte[READ_BYTES];
    long read = 0;
    FastGzip gzip = new FastGzip(sink);
    try {
      long sinceFlush = 0;
      int n;
      while ((n = source.read(buffer)) > 0) {
        read += n;
        sink.sourceOffset = read;
        gzip.write(buffer, 0, n);
        sinceFlush += n;
        if (sinceFlush >= PROGRESS_SOURCE_BYTES && sink.buffered() > 0) {
          sink.sendBuffered();
          sinceFlush = 0;
        }
      }
      gzip.finish();
      sink.sendBuffered();
    } catch (TooLargeSignal tooLarge) {
      return new Result(ArtifactEnd.ARTIFACT_END_TOO_LARGE, sink.sent, null, read);
    } catch (InterruptedIOException interrupted) {
      throw interrupted.cause;
    } finally {
      gzip.end();
    }
    return new Result(ArtifactEnd.ARTIFACT_END_COMPLETE, sink.sent, digest.digest(), read);
  }

  /**
   * gzip at {@link Deflater#BEST_SPEED} (the least CPU on the application's host; a heap dump still
   * compresses well), whose deflater is released even when the stream is abandoned.
   */
  private static final class FastGzip extends GZIPOutputStream {
    FastGzip(OutputStream out) throws IOException {
      super(out, READ_BYTES);
      def.setLevel(Deflater.BEST_SPEED);
    }

    void end() {
      def.end();
    }
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is part of every Java platform", e);
    }
  }

  /** Carries an interrupt out of the output stream (whose methods throw IOException only). */
  private static final class InterruptedIOException extends IOException {
    private static final long serialVersionUID = 1L;
    final transient InterruptedException cause;

    InterruptedIOException(InterruptedException cause) {
      super("interrupted", null);
      this.cause = cause;
    }
  }

  /** Collects gzip output into chunks and sends each one paced, once the call is ready. */
  private final class ChunkSink extends OutputStream {
    private final ArtifactUploader.Upload upload;
    private final MessageDigest digest;
    private final byte[] chunk = new byte[CHUNK_BYTES];
    private int length;
    long sent;
    long sourceOffset;
    private long startNanos = Long.MIN_VALUE;

    ChunkSink(ArtifactUploader.Upload upload, MessageDigest digest) {
      this.upload = upload;
      this.digest = digest;
    }

    int buffered() {
      return length;
    }

    @Override
    public void write(int b) throws IOException {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      while (len > 0) {
        int room = CHUNK_BYTES - length;
        int n = Math.min(room, len);
        System.arraycopy(b, off, chunk, length, n);
        length += n;
        off += n;
        len -= n;
        if (length == CHUNK_BYTES) {
          sendBuffered();
        }
      }
    }

    void sendBuffered() throws IOException {
      if (length == 0) {
        return;
      }
      if (sent + length > maxEncodedBytes) {
        throw new TooLargeSignal();
      }
      try {
        pace();
        if (upload.ended() || !upload.awaitReady(READY_WAIT_MILLIS)) {
          throw new StalledException(
              upload.ended()
                  ? "the upload call ended early"
                  : "the collector did not take data for " + READY_WAIT_MILLIS + " ms");
        }
      } catch (InterruptedException e) {
        throw new InterruptedIOException(e);
      }
      upload.send(
          ArtifactChunk.newBuilder()
              .setData(
                  ArtifactData.newBuilder()
                      .setData(ByteString.copyFrom(chunk, 0, length))
                      .setSourceOffset(sourceOffset))
              .build());
      digest.update(chunk, 0, length);
      sent += length;
      length = 0;
    }

    /** Waits until {@code sent} bytes are due at {@code maxRate} bytes per second. */
    private void pace() throws InterruptedException {
      long now = pacer.nanoTime();
      if (startNanos == Long.MIN_VALUE) {
        startNanos = now;
        return;
      }
      long dueNanos = startNanos + (long) ((double) sent * 1_000_000_000d / maxRate);
      long wait = dueNanos - now;
      if (wait > 0) {
        pacer.sleepNanos(wait);
      }
    }
  }
}
