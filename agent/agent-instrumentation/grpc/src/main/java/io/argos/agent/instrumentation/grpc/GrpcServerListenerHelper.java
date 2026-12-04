/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.Scope;
import io.argos.agent.bootstrap.TraceContext;
import io.grpc.ForwardingServerCallListener;
import io.grpc.ServerCall;
import io.grpc.Status;

/**
 * The request listener of a recorded server call (ADR-0010 C-281 (3)): every callback runs with the
 * call's transaction bound to its thread (the service method runs in {@code onHalfClose} for unary
 * and server-streaming calls, in {@code startCall} and {@code onMessage} for client and
 * bidirectional streaming), so that its SQL and outgoing calls become steps of the transaction.
 * {@code onCancel} ends the transaction with DEADLINE_EXCEEDED (504) when the call's deadline
 * passed, else CANCELLED (499); a callback that throws ends it with UNKNOWN (500, as grpc-java
 * closes the call; the cancellation status when the call was cancelled before) and the exception,
 * which passes on unchanged. A transaction already ended by {@link GrpcServerCallHelper#close} is
 * not changed.
 */
public final class GrpcServerListenerHelper<ReqT>
    extends ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT> {
  private final GrpcServerCallHelper<ReqT, ?> call;
  private final TraceContext context;

  GrpcServerListenerHelper(
      ServerCall.Listener<ReqT> delegate,
      GrpcServerCallHelper<ReqT, ?> call,
      TraceContext context) {
    super(delegate);
    this.call = call;
    this.context = context;
  }

  @Override
  public void onMessage(ReqT message) {
    Scope scope = Argos.tracer().activate(context);
    try {
      super.onMessage(message);
    } catch (Throwable error) {
      call.end(GrpcServerCallHelper.thrown(), error);
      throw error;
    } finally {
      scope.close();
    }
  }

  @Override
  public void onHalfClose() {
    Scope scope = Argos.tracer().activate(context);
    try {
      super.onHalfClose();
    } catch (Throwable error) {
      call.end(GrpcServerCallHelper.thrown(), error);
      throw error;
    } finally {
      scope.close();
    }
  }

  @Override
  public void onReady() {
    Scope scope = Argos.tracer().activate(context);
    try {
      super.onReady();
    } finally {
      scope.close();
    }
  }

  @Override
  public void onCancel() {
    Scope scope = Argos.tracer().activate(context);
    try {
      super.onCancel();
    } finally {
      scope.close();
      call.end(GrpcServerCallHelper.cancelled(), null);
    }
  }

  @Override
  public void onComplete() {
    Scope scope = Argos.tracer().activate(context);
    try {
      super.onComplete();
    } finally {
      scope.close();
      // Normally ended by close() already; a call closed past the agent's call ends as OK.
      call.end(Status.OK, null);
    }
  }
}
