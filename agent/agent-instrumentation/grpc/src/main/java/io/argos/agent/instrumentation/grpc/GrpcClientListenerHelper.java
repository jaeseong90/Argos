/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import io.grpc.ClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.Status;

/**
 * The response listener of a recorded client call (ADR-0010 C-281 (3)): counts the responses of a
 * streaming call and closes the call's step at {@link #onClose}, with the HTTP status of the gRPC
 * code ({@link GrpcStatusHelper#httpStatus}) and the failure the tracer classifies ({@link
 * GrpcStatusHelper#failure}), before the application's listener sees the close. The status, the
 * trailers and the messages reach the application unchanged.
 */
public final class GrpcClientListenerHelper<RespT>
    extends ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT> {
  private final GrpcClientCallHelper<?, RespT> call;
  private final TraceContext context;
  private final int seq;
  private final long hostId;
  private final long startNanos;
  private final String operation;

  /** Responses received; listener callbacks of one call never run concurrently. */
  private int received;

  private boolean closed;

  GrpcClientListenerHelper(
      ClientCall.Listener<RespT> delegate,
      GrpcClientCallHelper<?, RespT> call,
      TraceContext context,
      int seq,
      long hostId,
      long startNanos,
      String operation) {
    super(delegate);
    this.call = call;
    this.context = context;
    this.seq = seq;
    this.hostId = hostId;
    this.startNanos = startNanos;
    this.operation = operation;
  }

  @Override
  public void onMessage(RespT message) {
    if (call.streaming) {
      received++;
    }
    super.onMessage(message);
  }

  @Override
  public void onClose(Status status, Metadata trailers) {
    closeStep(status, null);
    super.onClose(status, trailers);
  }

  /** Closes the step once: with {@code status}, or with {@code error} when the start failed. */
  void closeStep(Status status, Throwable error) {
    if (closed) {
      return;
    }
    closed = true;
    try {
      Tracer tracer = Argos.tracer();
      long endNanos = System.nanoTime();
      String code = GrpcStatusHelper.code(status);
      if (seq >= 0 && (call.streaming || !"OK".equals(code))) {
        tracer.stepDetail(
            context,
            seq,
            GrpcStatusHelper.closedDetail(operation, code, call.streaming, call.sent, received));
      }
      tracer.httpEnd(
          context,
          seq,
          hostId,
          GrpcStatusHelper.httpStatus(code),
          error != null ? error : GrpcStatusHelper.failure(status),
          startNanos,
          endNanos);
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
  }
}
