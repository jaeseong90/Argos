/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import io.argos.proto.v1.ArtifactChunk;

/**
 * Opens {@code AgentService.UploadArtifact} calls (ADR-0010 C-282 (3), 11 §3): one call per
 * artifact, on the transport's channel with the token and the current session's ids, outside the
 * session stream and the batch sender. Implemented by the gRPC transport; a heap dump job uses it
 * from its own agent thread ({@code argos-artifact}), never from an application thread or the event
 * loop.
 */
public interface ArtifactUploader {
  /**
   * A new call, or null when there is no established session to bind it to (the caller fails the
   * artifact; there is no resume).
   */
  Upload open();

  /**
   * One {@code UploadArtifact} call. Its methods are called from one thread (the job's); only the
   * transport's callbacks run elsewhere.
   */
  interface Upload {
    /**
     * Waits until the call takes a message without buffering beyond gRPC's ready threshold (flow
     * control), at most {@code millis}.
     *
     * @return true when ready; false on timeout or when the call has ended
     */
    boolean awaitReady(long millis) throws InterruptedException;

    /** Sends one message (header, data or trailer). */
    void send(ArtifactChunk chunk);

    /** Ends the agent's side after the trailer. */
    void halfClose();

    /** Ends the call at once (the server discards what it received). */
    void cancel(String reason);

    /**
     * Waits for the server's answer, at most {@code millis}.
     *
     * @return the outcome, or null on timeout
     */
    Outcome await(long millis) throws InterruptedException;

    /** True once the call has ended (closed by the server, cancelled or failed). */
    boolean ended();
  }

  /** How a call ended. */
  final class Outcome {
    private final boolean ok;
    private final String code;
    private final String description;
    private final long storedBytes;

    public Outcome(boolean ok, String code, String description, long storedBytes) {
      this.ok = ok;
      this.code = code == null ? "" : code;
      this.description = description == null ? "" : description;
      this.storedBytes = storedBytes;
    }

    /** True for status OK with an {@code ArtifactAck}. */
    public boolean ok() {
      return ok;
    }

    /** The gRPC status code name ({@code OK}, {@code FAILED_PRECONDITION}, ...). */
    public String code() {
      return code;
    }

    /** The status description (the server's English reason; never logged by the agent). */
    public String description() {
      return description;
    }

    /** {@code ArtifactAck.stored_bytes}. */
    public long storedBytes() {
      return storedBytes;
    }
  }
}
