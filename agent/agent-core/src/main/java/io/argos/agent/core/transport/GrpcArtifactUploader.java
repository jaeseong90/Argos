/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.transport;

import io.argos.agent.core.command.ArtifactUploader;
import io.argos.proto.v1.ArtifactAck;
import io.argos.proto.v1.ArtifactChunk;
import io.grpc.ClientCall;
import io.grpc.Metadata;
import io.grpc.Status;

/**
 * {@link ArtifactUploader} on the transport's channel (ADR-0010 C-282 (3)): each upload is a
 * client-streaming {@code UploadArtifact} call of its own, next to the session stream and the batch
 * calls on the same HTTP/2 connection, so HTTP/2 flow control shares the connection between them.
 * The job thread sends; the call's callbacks ({@code argos-io}) only signal readiness and the end.
 */
final class GrpcArtifactUploader implements ArtifactUploader {
  private final GrpcTransport transport;

  GrpcArtifactUploader(GrpcTransport transport) {
    this.transport = transport;
  }

  @Override
  public Upload open() {
    GrpcUpload upload = new GrpcUpload();
    ClientCall<ArtifactChunk, ArtifactAck> call = transport.startArtifactCall(upload.listener());
    if (call == null) {
      return null;
    }
    upload.call = call;
    return upload;
  }

  /** One call; {@code send}, {@code halfClose} and {@code cancel} come from one thread. */
  static final class GrpcUpload implements Upload {
    private final Object lock = new Object();
    volatile ClientCall<ArtifactChunk, ArtifactAck> call;
    private boolean ended;
    private Outcome outcome;
    private ArtifactAck ack;

    ClientCall.Listener<ArtifactAck> listener() {
      return new ClientCall.Listener<ArtifactAck>() {
        @Override
        public void onMessage(ArtifactAck message) {
          synchronized (lock) {
            ack = message;
          }
        }

        @Override
        public void onReady() {
          synchronized (lock) {
            lock.notifyAll();
          }
        }

        @Override
        public void onClose(Status status, Metadata trailers) {
          synchronized (lock) {
            ended = true;
            outcome =
                new Outcome(
                    status.isOk() && ack != null,
                    status.getCode().name(),
                    status.getDescription(),
                    ack == null ? 0L : ack.getStoredBytes());
            lock.notifyAll();
          }
        }
      };
    }

    @Override
    public boolean awaitReady(long millis) throws InterruptedException {
      long end = System.nanoTime() + millis * 1_000_000L;
      synchronized (lock) {
        while (!ended && !call.isReady()) {
          long left = end - System.nanoTime();
          if (left <= 0) {
            return false;
          }
          // onReady() notifies; the timed wait also re-checks isReady() in case of a missed edge.
          lock.wait(Math.max(1L, Math.min(left / 1_000_000L, 250L)));
        }
        return !ended;
      }
    }

    @Override
    public void send(ArtifactChunk chunk) {
      call.sendMessage(chunk);
    }

    @Override
    public void halfClose() {
      call.halfClose();
    }

    @Override
    public void cancel(String reason) {
      call.cancel(reason, null);
    }

    @Override
    public Outcome await(long millis) throws InterruptedException {
      long end = System.nanoTime() + millis * 1_000_000L;
      synchronized (lock) {
        while (!ended) {
          long left = end - System.nanoTime();
          if (left <= 0) {
            return null;
          }
          lock.wait(Math.max(1L, left / 1_000_000L));
        }
        return outcome;
      }
    }

    @Override
    public boolean ended() {
      synchronized (lock) {
        return ended;
      }
    }
  }
}
