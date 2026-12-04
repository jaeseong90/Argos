/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ContextStore;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;

/**
 * The agent's gRPC client interceptor (ADR-0010 C-281 (3)), injected into the class loader of
 * grpc-java (10 §5.4) and added once to every {@code ManagedChannelImplBuilder} at {@code build()}
 * ({@link #install}). Every call it intercepts gets a {@link GrpcClientCallHelper}, which records
 * the call as an outgoing-call step of the transaction that created it. No static state: the
 * propagation keys are fields of the interceptor, one per channel.
 */
public final class GrpcClientHelper implements ClientInterceptor {
  final Metadata.Key<String> traceparent =
      Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);
  final Metadata.Key<String> tracestate =
      Metadata.Key.of("tracestate", Metadata.ASCII_STRING_MARSHALLER);

  /**
   * {@link GrpcChannelBuildAdvice}: adds one agent interceptor to {@code builder}, unless an
   * earlier {@code build()} of the same builder added it. {@code intercept} appends, so the agent's
   * interceptor runs before the application's and sees the call as the application made it.
   */
  @SuppressWarnings("rawtypes")
  public static void install(Object builder) {
    // Object in the signature: the advice that calls this is described from the agent jar, where no
    // grpc-java class exists; this helper lives in the application's loader and casts.
    if (!(builder instanceof ManagedChannelBuilder)) {
      return;
    }
    try {
      ContextStore<ManagedChannelBuilder, Boolean> installed =
          ContextStore.of(ManagedChannelBuilder.class, Boolean.class);
      ManagedChannelBuilder channelBuilder = (ManagedChannelBuilder) builder;
      if (installed.get(channelBuilder) != null) {
        return;
      }
      installed.put(channelBuilder, Boolean.TRUE);
      channelBuilder.intercept(new GrpcClientHelper());
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
    }
  }

  @Override
  public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
      MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
    ClientCall<ReqT, RespT> call = next.newCall(method, callOptions);
    if (Argos.skip(GrpcModule.MODULE_ID)) {
      return call;
    }
    try {
      String authority = callOptions.getAuthority();
      return new GrpcClientCallHelper<ReqT, RespT>(
          call,
          this,
          Argos.tracer().current(),
          GrpcStatusHelper.method(method.getFullMethodName()),
          authority != null ? authority : next.authority(),
          method.getType() != MethodDescriptor.MethodType.UNARY);
    } catch (Throwable t) {
      Argos.tracer().moduleError(GrpcModule.MODULE_ID, t);
      return call;
    }
  }
}
