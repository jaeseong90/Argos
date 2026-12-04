/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Deadline;
import io.grpc.ForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.Status;

/**
 * The server call of a recorded transaction (ADR-0010 C-281 (3)): {@link #close} ends the
 * transaction with the HTTP status of the gRPC code ({@link GrpcStatusHelper#httpStatus}), the
 * error class {@code grpc.<CODE>} only for a server error (HTTP status 500 or more: UNKNOWN,
 * DEADLINE_EXCEEDED, UNIMPLEMENTED, INTERNAL, UNAVAILABLE, DATA_LOSS; the OpenTelemetry server
 * rule), with the status description as the error message (masked and cut by the tracer like an
 * exception message) and the status cause as the error (its stack becomes the ERROR step). A 4xx or
 * 499 status (NOT_FOUND, CANCELLED, ...) is kept as the status only and is no error, like an HTTP
 * 404. A call that was cancelled before the application closed it (its deadline passed, the client
 * cancelled) ends with that cancellation instead: the client never sees the application's status.
 * The status and trailers reach grpc-java unchanged.
 */
public final class GrpcServerCallHelper<ReqT, RespT>
    extends ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT> {
  private final TraceContext context;

  GrpcServerCallHelper(ServerCall<ReqT, RespT> delegate, TraceContext context) {
    super(delegate);
    this.context = context;
  }

  @Override
  public void close(Status status, Metadata trailers) {
    Status recorded = status;
    try {
      if (isCancelled()) {
        recorded = cancelled();
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
    try {
      super.close(status, trailers);
    } finally {
      end(recorded, null);
    }
  }

  /**
   * Ends the transaction (the tracer keeps the first end only): with {@code status}, and {@code
   * error} instead of the status cause when a callback threw.
   */
  void end(Status status, Throwable error) {
    try {
      String code = GrpcStatusHelper.code(status);
      boolean failed = GrpcStatusHelper.serverError(code);
      Argos.tracer()
          .end(
              context,
              GrpcStatusHelper.httpStatus(code),
              GrpcStatusHelper.errorClass(code),
              !failed || status == null ? null : status.getDescription(),
              !failed ? null : error != null ? error : status == null ? null : status.getCause(),
              System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
  }

  /**
   * The status of a callback that threw: UNKNOWN, as grpc-java closes such a call, unless the
   * call's context was cancelled before ({@link #cancelled}).
   */
  static Status thrown() {
    try {
      if (Context.current().isCancelled()) {
        return cancelled();
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
    return Status.UNKNOWN;
  }

  /**
   * DEADLINE_EXCEEDED when the deadline of the current call context passed, else CANCELLED (the
   * listener callbacks and the application's close run in the call's context). The context's own
   * cancellation cause is not enough: the client cancels the stream at its deadline, and its
   * cancellation can reach the server before the server's deadline timer fires (grpc-java 1.36 over
   * the in-process transport), so an expired deadline of the context counts as well.
   */
  static Status cancelled() {
    try {
      Context current = Context.current();
      Status status = Contexts.statusFromCancelled(current);
      if (status != null && status.getCode() == Status.Code.DEADLINE_EXCEEDED) {
        return Status.DEADLINE_EXCEEDED;
      }
      Deadline deadline = current.getDeadline();
      if (deadline != null && deadline.isExpired()) {
        return Status.DEADLINE_EXCEEDED;
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
    return Status.CANCELLED;
  }
}
