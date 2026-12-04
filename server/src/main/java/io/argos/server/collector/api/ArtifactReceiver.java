/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.collector.api;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.ArtifactHeader;
import io.argos.proto.v1.ArtifactTrailer;

/**
 * Where the collector hands {@code UploadArtifact} calls (ADR-0010 C-282 (3)): the heap dump store.
 * Every method is called on the call's gRPC thread, one message at a time; a refusal is a {@link
 * Refusal} whose code becomes the call's status.
 */
public interface ArtifactReceiver {

  /** The data bytes of one {@code ArtifactData} at most (11 §4: 1 MiB). */
  int MAX_DATA_BYTES = 1 << 20;

  /**
   * Starts the upload of {@code header} for the session's instance.
   *
   * @param appId the session's application
   * @param instanceId the session's instance
   * @throws Refusal {@code FAILED_PRECONDITION} without a matching pending command, {@code
   *     RESOURCE_EXHAUSTED} when the storage is full, {@code INVALID_ARGUMENT} for a bad header
   */
  Upload start(int appId, int instanceId, ArtifactHeader header) throws Refusal;

  /** One running upload. */
  interface Upload {
    /**
     * One {@code ArtifactData}.
     *
     * @throws Refusal {@code RESOURCE_EXHAUSTED} beyond a cap, {@code INVALID_ARGUMENT} for an
     *     oversized message, {@code INTERNAL} when the file cannot be written
     */
    void data(ByteString data, long sourceOffset) throws Refusal;

    /**
     * The trailer: the upload ends.
     *
     * @return the stored bytes ({@code ArtifactAck.stored_bytes})
     * @throws Refusal {@code INVALID_ARGUMENT} when the size or the SHA-256 differ
     */
    long finish(ArtifactTrailer trailer) throws Refusal;

    /** The call ended without a trailer ({@code code}: why); nothing is kept. */
    void abort(String code);

    /** Nanoseconds ({@link System#nanoTime()}) of the last message. */
    long lastActivityNanos();
  }

  /** A refusal: the gRPC status code name and an English description (no artifact content). */
  final class Refusal extends Exception {
    private static final long serialVersionUID = 1L;

    private final String status;
    private final String code;

    /**
     * @param status the gRPC status code name ({@code FAILED_PRECONDITION}, ...)
     * @param code the {@code heap_dumps.error_code} / metric reason
     * @param description the status description
     */
    public Refusal(String status, String code, String description) {
      super(description, null, false, false);
      this.status = status;
      this.code = code;
    }

    /** The gRPC status code name. */
    public String status() {
      return status;
    }

    /** The reason code. */
    public String code() {
      return code;
    }
  }
}
