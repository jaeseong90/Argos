/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.collector;

import io.argos.proto.v1.ArtifactAck;
import io.argos.proto.v1.ArtifactChunk;
import io.argos.server.collector.api.ArtifactReceiver;
import io.argos.server.collector.grpc.Inbound;
import io.argos.server.session.AgentSession;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code UploadArtifact} (ADR-0010 C-282 (3), 12 §3.2): the client-streaming call of one artifact,
 * bound to the calling session ({@link CollectorCalls#SESSION}, set by the {@code
 * SessionInterceptor} after the token and session checks of every data call). The first message
 * must be the header, then data, then one trailer; anything else, a message above the collector's
 * size limit ({@link Inbound} violation) or a data message above {@value
 * ArtifactReceiver#MAX_DATA_BYTES} bytes ends the call with {@code INVALID_ARGUMENT} and discards
 * the upload. A call without a message for {@code idleTimeout} is ended with {@code
 * DEADLINE_EXCEEDED} ({@code upload_timeout}). Refusals of the {@link ArtifactReceiver} become the
 * call's status. One {@code WARN} line per refused or broken upload (code only, never content).
 *
 * <p>gRPC delivers the messages of a call one at a time and requests the next one when {@code
 * onNext} returns, so a slow disk slows the agent (flow control) instead of buffering. The answers
 * of a call ({@code onNext}/{@code onError}/{@code onCompleted}) are made under the call's lock,
 * because the idle check runs on another thread.
 */
public final class ArtifactUploadCall
    implements ServerCalls.ClientStreamingMethod<Inbound<ArtifactChunk>, ArtifactAck> {

  /** The idle time after which a call is ended. */
  public static final Duration IDLE_TIMEOUT = Duration.ofSeconds(60);

  private static final Logger LOG = LoggerFactory.getLogger(ArtifactUploadCall.class);

  private final ArtifactReceiver receiver;
  private final CollectorMetrics metrics;
  private final long idleNanos;
  private final Set<Call> open = ConcurrentHashMap.newKeySet();

  /**
   * @param receiver the store of the artifacts
   * @param metrics the collector counters
   * @param timer runs the idle check every {@code idleTimeout / 6}
   * @param idleTimeout the idle time after which a call ends
   */
  public ArtifactUploadCall(
      ArtifactReceiver receiver,
      CollectorMetrics metrics,
      ScheduledExecutorService timer,
      Duration idleTimeout) {
    this.receiver = Objects.requireNonNull(receiver, "receiver");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.idleNanos = idleTimeout.toNanos();
    long period = Math.max(1L, idleTimeout.toMillis() / 6);
    var unused =
        timer.scheduleWithFixedDelay(this::checkIdle, period, period, TimeUnit.MILLISECONDS);
  }

  @Override
  public StreamObserver<Inbound<ArtifactChunk>> invoke(StreamObserver<ArtifactAck> response) {
    Call call = new Call(response, CollectorCalls.SESSION.get());
    open.add(call);
    return call;
  }

  /** Ends the calls without a message for longer than the idle timeout. */
  void checkIdle() {
    long now = System.nanoTime();
    for (Call call : open) {
      call.expireIfIdle(now);
    }
  }

  /** Calls open now (tests). */
  int openCalls() {
    return open.size();
  }

  /** One call. */
  private final class Call implements StreamObserver<Inbound<ArtifactChunk>> {
    private final StreamObserver<ArtifactAck> response;
    private final AgentSession session;
    private final long startedNanos = System.nanoTime();
    private ArtifactReceiver.Upload upload;
    private boolean ended;

    Call(StreamObserver<ArtifactAck> response, AgentSession session) {
      this.response = response;
      this.session = session;
    }

    @Override
    public synchronized void onNext(Inbound<ArtifactChunk> in) {
      if (ended) {
        return;
      }
      if (in.rejected()) {
        fail(
            "INVALID_ARGUMENT", "invalid_upload", "The artifact message is too large or malformed");
        return;
      }
      ArtifactChunk chunk = in.message();
      try {
        switch (chunk.getPartCase()) {
          case HEADER -> {
            if (upload != null) {
              fail("INVALID_ARGUMENT", "invalid_upload", "A second artifact header");
              return;
            }
            if (session == null) {
              fail("FAILED_PRECONDITION", "no_session", CollectorCalls.SESSION_REQUIRED);
              return;
            }
            upload = receiver.start(session.appId(), session.instanceId(), chunk.getHeader());
          }
          case DATA -> {
            if (upload == null) {
              fail("INVALID_ARGUMENT", "invalid_upload", "Artifact data before the header");
              return;
            }
            if (chunk.getData().getData().size() > ArtifactReceiver.MAX_DATA_BYTES) {
              fail("INVALID_ARGUMENT", "invalid_upload", "An artifact data message above 1 MiB");
              return;
            }
            upload.data(chunk.getData().getData(), chunk.getData().getSourceOffset());
          }
          case TRAILER -> {
            if (upload == null) {
              fail("INVALID_ARGUMENT", "invalid_upload", "An artifact trailer before the header");
              return;
            }
            long stored = upload.finish(chunk.getTrailer());
            ended = true;
            open.remove(this);
            metrics.received("artifact", 1);
            response.onNext(ArtifactAck.newBuilder().setStoredBytes(stored).build());
            response.onCompleted();
          }
          default -> fail("INVALID_ARGUMENT", "invalid_upload", "An empty artifact message");
        }
      } catch (ArtifactReceiver.Refusal refusal) {
        refuse(refusal);
      } catch (RuntimeException e) {
        LOG.warn("An artifact upload failed: {}", e.getClass().getSimpleName());
        fail("INTERNAL", "upload_failed", "The artifact could not be stored");
      }
    }

    private void refuse(ArtifactReceiver.Refusal refusal) {
      ended = true;
      open.remove(this);
      // The receiver already ended its upload (if one was started).
      metrics.rejected("artifact_" + refusal.code());
      LOG.warn("An artifact upload was refused: {}", refusal.code());
      response.onError(
          Status.fromCode(Status.Code.valueOf(refusal.status()))
              .withDescription(refusal.getMessage())
              .asRuntimeException());
    }

    private void fail(String status, String code, String description) {
      ended = true;
      open.remove(this);
      if (upload != null) {
        upload.abort(code);
      }
      metrics.rejected("artifact_" + code);
      LOG.warn("An artifact upload ended: {}", code);
      response.onError(
          Status.fromCode(Status.Code.valueOf(status))
              .withDescription(description)
              .asRuntimeException());
    }

    synchronized void expireIfIdle(long now) {
      if (ended) {
        return;
      }
      long last = upload == null ? startedNanos : upload.lastActivityNanos();
      if (now - last >= idleNanos) {
        fail("DEADLINE_EXCEEDED", "upload_timeout", "No artifact data for too long");
      }
    }

    @Override
    public synchronized void onError(Throwable t) {
      // The agent cancelled or the connection broke.
      if (ended) {
        return;
      }
      ended = true;
      open.remove(this);
      if (upload != null) {
        upload.abort("upload_failed");
      }
    }

    @Override
    public synchronized void onCompleted() {
      if (!ended) {
        fail("INVALID_ARGUMENT", "invalid_upload", "The artifact call ended without a trailer");
      }
    }
  }
}
