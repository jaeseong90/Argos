/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import io.grpc.ClientCall;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.Status;

/**
 * One client call of the agent's interceptor (ADR-0010 C-281 (3)): at {@link #start} the call's
 * transaction (the one current when the call was created, else the one current at the start) gets
 * an external-call step of {@code grpc://<authority>} whose operation is the full method name, and
 * the call's {@code Metadata} the propagation headers the tracer decides for the authority's host
 * (C-142: {@code propagation.exclude-hosts} sets none, the application's own {@code traceparent} is
 * kept with {@code propagation.preserve-incoming} and named in the operation, an {@code argos=}
 * entry only for {@code propagation.argos-state.hosts}). The step closes when the call closes
 * ({@link GrpcClientListenerHelper#onClose}), on whatever thread: blocking, future and async stubs
 * alike. Streaming calls are one step; their messages are only counted. Nothing of the messages or
 * of other metadata is read. A call outside a transaction is passed through untouched.
 */
public final class GrpcClientCallHelper<ReqT, RespT>
    extends ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT> {
  private final GrpcClientHelper keys;
  private final TraceContext created;
  private final String method;
  private final String authority;
  final boolean streaming;

  /**
   * Messages the application sent: one sending thread at a time (grpc-java's {@code ClientCall} is
   * not thread-safe), read at the close, which the transport orders after the last send.
   */
  int sent;

  GrpcClientCallHelper(
      ClientCall<ReqT, RespT> delegate,
      GrpcClientHelper keys,
      TraceContext created,
      String method,
      String authority,
      boolean streaming) {
    super(delegate);
    this.keys = keys;
    this.created = created;
    this.method = method;
    this.authority = authority;
    this.streaming = streaming;
  }

  @Override
  public void start(ClientCall.Listener<RespT> responseListener, Metadata headers) {
    GrpcClientListenerHelper<RespT> listener = null;
    try {
      listener = open(responseListener, headers);
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
      listener = null;
    }
    if (listener == null) {
      super.start(responseListener, headers);
      return;
    }
    try {
      super.start(listener, headers);
    } catch (Throwable error) {
      listener.closeStep(Status.UNKNOWN, error);
      throw error;
    }
  }

  @Override
  public void sendMessage(ReqT message) {
    if (streaming) {
      sent++;
    }
    super.sendMessage(message);
  }

  /**
   * Opens the step and sets the propagation headers; returns the listener that closes the step, or
   * null when the call has no transaction or the step is not recorded.
   */
  private GrpcClientListenerHelper<RespT> open(
      ClientCall.Listener<RespT> responseListener, Metadata headers) {
    Tracer tracer = Argos.tracer();
    TraceContext context = created != null ? created : tracer.current();
    if (context == null || responseListener == null) {
      return null;
    }
    long startNanos = System.nanoTime();
    String[] address = GrpcStatusHelper.hostPort(authority);
    String host = address == null ? null : address[0];
    int port = address == null || address[1] == null ? 0 : Integer.parseInt(address[1], 10);
    long hostId = host == null ? 0L : tracer.hostId(GrpcStatusHelper.SCHEME, host, port);
    if (hostId == 0L) {
      hostId = tracer.hostId(GrpcStatusHelper.SCHEME, "unknown", 0);
    }
    String preserved = propagate(tracer, context, host, headers);
    String operation = preserved == null ? method : method + " " + preserved;
    int seq = tracer.callStart(context, StepType.HTTP, hostId, operation, startNanos);
    return new GrpcClientListenerHelper<RespT>(
        responseListener, this, context, seq, hostId, startNanos, operation);
  }

  /**
   * Sets {@code traceparent} and {@code tracestate} on {@code headers} as the tracer decides for
   * {@code host}; returns the application's own {@code traceparent} when it was kept (else null).
   */
  private String propagate(Tracer tracer, TraceContext context, String host, Metadata headers) {
    if (headers == null) {
      return null;
    }
    String existingParent = headers.get(keys.traceparent);
    String[] out =
        tracer.outgoingHeaders(
            context, host == null ? "unknown" : host, existingParent, headers.get(keys.tracestate));
    if (out == null) {
      return null;
    }
    if (out[0] != null) {
      headers.removeAll(keys.traceparent);
      headers.put(keys.traceparent, out[0]);
    }
    if (out[1] != null) {
      headers.removeAll(keys.tracestate);
      headers.put(keys.tracestate, out[1]);
    }
    return out[0] == null ? existingParent : null;
  }
}
