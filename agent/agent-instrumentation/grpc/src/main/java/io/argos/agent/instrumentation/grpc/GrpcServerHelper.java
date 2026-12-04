/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.CaptureConfig;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * The agent's gRPC server interceptor (ADR-0010 C-281 (3)), injected into the class loader of
 * grpc-java (10 §5.4) and added once to every {@code ServerImplBuilder} at {@code build()} ({@link
 * #install}), after the application's interceptors: it runs first.
 *
 * <p>Each call is one transaction of kind {@code HTTP} (no new kind: XLog, statistics, alerts and
 * the application map take it as they take HTTP requests) with method {@code GRPC}, path and
 * service name {@code /pkg.Service/Method} and {@code GRPC /pkg.Service/Method} (fixed), the
 * incoming {@code traceparent}/{@code tracestate} metadata adopted (10 §8), the client address by
 * {@code capture.remote-ip}, and the request exclusion rules (10 §7.2) applied to method {@code
 * GRPC} and that path ({@code user-agent} is read for the rules only). The transaction begins here
 * on the thread that starts the call, is unbound from it when the call has started, is bound to the
 * threads of the call's listener callbacks ({@link GrpcServerListenerHelper}) and ends when the
 * call closes ({@link GrpcServerCallHelper#close}), is cancelled, or a callback throws. Streaming
 * calls are one transaction from start to close. Message contents and other metadata values are
 * never read. A call that starts on a thread that already runs a transaction (an in-process call on
 * a direct executor) is part of that transaction and gets none of its own.
 */
public final class GrpcServerHelper implements ServerInterceptor {
  /** Method text of every gRPC transaction. */
  static final String METHOD = "GRPC";

  final Metadata.Key<String> traceparent =
      Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);
  final Metadata.Key<String> tracestate =
      Metadata.Key.of("tracestate", Metadata.ASCII_STRING_MARSHALLER);
  final Metadata.Key<String> userAgent =
      Metadata.Key.of("user-agent", Metadata.ASCII_STRING_MARSHALLER);

  /** {@link GrpcServerBuildAdvice}: adds one agent interceptor to {@code builder}. */
  @SuppressWarnings("rawtypes")
  public static void install(Object builder) {
    if (!(builder instanceof ServerBuilder)) {
      return;
    }
    try {
      ContextStore<ServerBuilder, Boolean> installed =
          ContextStore.of(ServerBuilder.class, Boolean.class);
      ServerBuilder serverBuilder = (ServerBuilder) builder;
      if (installed.get(serverBuilder) != null) {
        return;
      }
      installed.put(serverBuilder, Boolean.TRUE);
      serverBuilder.intercept(new GrpcServerHelper());
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    if (Argos.skip(GrpcModule.MODULE_ID)) {
      return next.startCall(call, headers);
    }
    Tracer tracer = Argos.tracer();
    TraceContext context = null;
    try {
      context = begin(tracer, call, headers);
    } catch (Throwable t) {
      tracer.moduleError(GrpcModule.MODULE_ID, t);
      context = null;
    }
    if (context == null) {
      return next.startCall(call, headers);
    }
    GrpcServerCallHelper<ReqT, RespT> recorded =
        new GrpcServerCallHelper<ReqT, RespT>(call, context);
    ServerCall.Listener<ReqT> listener;
    try {
      listener = next.startCall(recorded, headers);
    } catch (Throwable error) {
      recorded.end(Status.UNKNOWN, error);
      throw error;
    } finally {
      if (tracer.current() == context) {
        // The call goes on in listener callbacks on other threads: unbind it from this one.
        tracer.activate(null);
      }
    }
    return new GrpcServerListenerHelper<ReqT>(listener, recorded, context);
  }

  /** Begins the call's transaction on this thread; null when none is recorded. */
  private TraceContext begin(Tracer tracer, ServerCall<?, ?> call, Metadata headers) {
    if (tracer.current() != null) {
      return null;
    }
    String path = "/" + GrpcStatusHelper.method(call.getMethodDescriptor().getFullMethodName());
    String reason = tracer.ignoreReason(METHOD, path, headers.get(userAgent));
    if (reason != null) {
      tracer.countIgnored(reason);
      return null;
    }
    String service = METHOD + " " + path;
    TraceContext context =
        tracer.begin(
            Kind.HTTP,
            service,
            System.nanoTime(),
            headers.get(traceparent),
            headers.get(tracestate));
    if (context == null) {
      return null;
    }
    String remote = null;
    if (tracer.capture().remoteIpMode() != CaptureConfig.REMOTE_IP_OFF) {
      SocketAddress address = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
      if (address instanceof InetSocketAddress
          && ((InetSocketAddress) address).getAddress() != null) {
        remote = ((InetSocketAddress) address).getAddress().getHostAddress();
      }
    }
    tracer.setHttpRequest(context, METHOD, path, null, remote, null);
    tracer.setServiceName(context, service, true);
    return context;
  }
}
