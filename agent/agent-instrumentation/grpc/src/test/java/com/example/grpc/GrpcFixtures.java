/* SPDX-License-Identifier: Apache-2.0 */
package com.example.grpc;

import io.argos.agent.bootstrap.Argos;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A grpc-java service and its clients for the module tests, without code generation (a string
 * marshaller). Every signature uses JDK types only, so that the test classes never load a grpc-java
 * class before the module is installed. Service {@code demo.Greeter}:
 *
 * <ul>
 *   <li>{@code SayHello} (unary): {@code hello <request>}; records the propagation headers it
 *       received and the Argos transaction current in the handler;
 *   <li>{@code Fail} (unary): closes with the status code named by the request;
 *   <li>{@code Throw} (unary): the handler throws;
 *   <li>{@code Slow} (unary): answers after the requested milliseconds;
 *   <li>{@code StreamHellos} (server streaming): the requested number of responses;
 *   <li>{@code Collect} (client streaming): the number of requests received.
 * </ul>
 */
public final class GrpcFixtures {
  public static final String SERVICE = "demo.Greeter";

  static final MethodDescriptor.Marshaller<String> STRING =
      new MethodDescriptor.Marshaller<String>() {
        @Override
        public InputStream stream(String value) {
          return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String parse(InputStream stream) {
          try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int n;
            while ((n = stream.read(buffer)) >= 0) {
              out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
          } catch (IOException e) {
            throw new IllegalStateException(e);
          }
        }
      };

  static final Metadata.Key<String> TRACEPARENT =
      Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> TRACESTATE =
      Metadata.Key.of("tracestate", Metadata.ASCII_STRING_MARSHALLER);

  /** Propagation headers of the last call the service received. */
  public static volatile String seenTraceparent;

  public static volatile String seenTracestate;

  /** The Argos transaction current in the last SayHello handler (a TraceContext), or null. */
  public static volatile Object handlerContext;

  private GrpcFixtures() {}

  static MethodDescriptor<String, String> method(String name, MethodDescriptor.MethodType type) {
    return MethodDescriptor.<String, String>newBuilder()
        .setType(type)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
        .setRequestMarshaller(STRING)
        .setResponseMarshaller(STRING)
        .build();
  }

  static final MethodDescriptor<String, String> SAY_HELLO =
      method("SayHello", MethodDescriptor.MethodType.UNARY);
  static final MethodDescriptor<String, String> FAIL =
      method("Fail", MethodDescriptor.MethodType.UNARY);
  static final MethodDescriptor<String, String> THROW =
      method("Throw", MethodDescriptor.MethodType.UNARY);
  static final MethodDescriptor<String, String> SLOW =
      method("Slow", MethodDescriptor.MethodType.UNARY);
  static final MethodDescriptor<String, String> STREAM =
      method("StreamHellos", MethodDescriptor.MethodType.SERVER_STREAMING);
  static final MethodDescriptor<String, String> COLLECT =
      method("Collect", MethodDescriptor.MethodType.CLIENT_STREAMING);

  static MethodDescriptor<String, String> unary(String name) {
    if ("Fail".equals(name)) {
      return FAIL;
    }
    if ("Throw".equals(name)) {
      return THROW;
    }
    if ("Slow".equals(name)) {
      return SLOW;
    }
    return SAY_HELLO;
  }

  static ServerServiceDefinition service() {
    ServerServiceDefinition definition =
        ServerServiceDefinition.builder(SERVICE)
            .addMethod(
                SAY_HELLO,
                ServerCalls.asyncUnaryCall(
                    (String request, StreamObserver<String> response) -> {
                      handlerContext = Argos.tracer().current();
                      response.onNext("hello " + request);
                      response.onCompleted();
                    }))
            .addMethod(
                FAIL,
                ServerCalls.asyncUnaryCall(
                    (String request, StreamObserver<String> response) ->
                        response.onError(
                            Status.Code.valueOf(request)
                                .toStatus()
                                .withDescription("failed " + request)
                                .asRuntimeException())))
            .addMethod(
                THROW,
                ServerCalls.asyncUnaryCall(
                    (String request, StreamObserver<String> response) -> {
                      throw new IllegalStateException("boom " + request);
                    }))
            .addMethod(
                SLOW,
                ServerCalls.asyncUnaryCall(
                    (String request, StreamObserver<String> response) -> {
                      try {
                        Thread.sleep(Long.parseLong(request));
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      response.onNext("slow " + request);
                      response.onCompleted();
                    }))
            .addMethod(
                STREAM,
                ServerCalls.asyncServerStreamingCall(
                    (String request, StreamObserver<String> response) -> {
                      int n = Integer.parseInt(request);
                      for (int i = 0; i < n; i++) {
                        response.onNext("hello " + i);
                      }
                      response.onCompleted();
                    }))
            .addMethod(
                COLLECT,
                ServerCalls.asyncClientStreamingCall(
                    (StreamObserver<String> response) ->
                        new StreamObserver<String>() {
                          private int count;

                          @Override
                          public void onNext(String value) {
                            count++;
                          }

                          @Override
                          public void onError(Throwable t) {}

                          @Override
                          public void onCompleted() {
                            response.onNext(String.valueOf(count));
                            response.onCompleted();
                          }
                        }))
            .build();
    return ServerInterceptors.intercept(definition, new HeaderCapture());
  }

  /** The application's own interceptor: records the propagation headers it receives. */
  static final class HeaderCapture implements ServerInterceptor {
    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      seenTraceparent = headers.get(TRACEPARENT);
      seenTracestate = headers.get(TRACESTATE);
      return next.startCall(call, headers);
    }
  }

  // --- servers and channels ----------------------------------------------------------------

  public static Object startInProcess(String name) throws IOException {
    return InProcessServerBuilder.forName(name).addService(service()).build().start();
  }

  /** A server of the transport the class path provides (Netty in testLatest) on {@code port}. */
  public static Object startNetty(int port) throws IOException {
    return ServerBuilder.forPort(port).addService(service()).build().start();
  }

  /** True when a network transport (Netty) is on the class path. */
  public static boolean networkTransport() {
    try {
      Class.forName("io.grpc.netty.NettyServerBuilder");
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  public static void stop(Object server) throws InterruptedException {
    if (server != null) {
      ((Server) server).shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  public static Object inProcessChannel(String name) {
    return InProcessChannelBuilder.forName(name).build();
  }

  public static Object plainChannel(String host, int port) {
    return ManagedChannelBuilder.forAddress(host, port).usePlaintext().build();
  }

  /** Builds a second channel from one builder: the agent's interceptor is added once. */
  public static Object[] twoChannelsFromOneBuilder(String name) {
    InProcessChannelBuilder builder = InProcessChannelBuilder.forName(name);
    return new Object[] {builder.build(), builder.build()};
  }

  public static void close(Object channel) throws InterruptedException {
    if (channel != null) {
      ((ManagedChannel) channel).shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  // --- calls (results: {response or null, status code name, cause class or null}) ----------

  private static Channel withHeaders(Object channel, String ownTraceparent) {
    Channel plain = (Channel) channel;
    if (ownTraceparent == null) {
      return plain;
    }
    Metadata extra = new Metadata();
    extra.put(TRACEPARENT, ownTraceparent);
    return ClientInterceptors.intercept(plain, MetadataUtils.newAttachHeadersInterceptor(extra));
  }

  private static CallOptions options(long deadlineMs) {
    return deadlineMs > 0
        ? CallOptions.DEFAULT.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
        : CallOptions.DEFAULT;
  }

  private static String[] failed(Throwable error) {
    Throwable t = error;
    if (t instanceof ExecutionException && t.getCause() != null) {
      t = t.getCause();
    }
    if (t instanceof StatusRuntimeException) {
      Status status = ((StatusRuntimeException) t).getStatus();
      return new String[] {
        null,
        status.getCode().name(),
        status.getCause() == null ? null : status.getCause().getClass().getName()
      };
    }
    return new String[] {null, "THROWN", t.getClass().getName()};
  }

  /** A blocking-stub style unary call of {@code method} (SayHello, Fail, Throw, Slow). */
  public static String[] blocking(
      Object channel, String method, String request, long deadlineMs, String ownTraceparent) {
    try {
      String response =
          ClientCalls.blockingUnaryCall(
              withHeaders(channel, ownTraceparent), unary(method), options(deadlineMs), request);
      return new String[] {response, "OK", null};
    } catch (RuntimeException e) {
      return failed(e);
    }
  }

  /** A future-stub style unary call. */
  public static String[] future(Object channel, String method, String request) {
    ClientCall<String, String> call =
        ((Channel) channel).newCall(unary(method), CallOptions.DEFAULT);
    try {
      return new String[] {
        ClientCalls.futureUnaryCall(call, request).get(10, TimeUnit.SECONDS), "OK", null
      };
    } catch (Exception e) {
      return failed(e);
    }
  }

  /** An async-stub style unary call; {@code [3]} is the name of the thread that completed it. */
  public static String[] async(Object channel, String method, String request)
      throws InterruptedException {
    ClientCall<String, String> call =
        ((Channel) channel).newCall(unary(method), CallOptions.DEFAULT);
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<String[]> result = new AtomicReference<String[]>();
    ClientCalls.asyncUnaryCall(
        call,
        request,
        new StreamObserver<String>() {
          private String value;

          @Override
          public void onNext(String v) {
            value = v;
          }

          @Override
          public void onError(Throwable t) {
            String[] r = failed(t);
            result.set(new String[] {r[0], r[1], r[2], Thread.currentThread().getName()});
            done.countDown();
          }

          @Override
          public void onCompleted() {
            result.set(new String[] {value, "OK", null, Thread.currentThread().getName()});
            done.countDown();
          }
        });
    if (!done.await(10, TimeUnit.SECONDS)) {
      throw new IllegalStateException("async call did not complete");
    }
    return result.get();
  }

  /** A blocking server-streaming call of {@code n} responses: {count, code, cause}. */
  public static String[] serverStream(Object channel, int n) {
    int count = 0;
    try {
      Iterator<String> it =
          ClientCalls.blockingServerStreamingCall(
              (Channel) channel, STREAM, CallOptions.DEFAULT, String.valueOf(n));
      while (it.hasNext()) {
        it.next();
        count++;
      }
      return new String[] {String.valueOf(count), "OK", null};
    } catch (RuntimeException e) {
      return failed(e);
    }
  }

  /** A client-streaming call of {@code n} requests: {the server's count, code, cause}. */
  public static String[] clientStream(Object channel, int n) throws InterruptedException {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<String[]> result = new AtomicReference<String[]>();
    StreamObserver<String> requests =
        ClientCalls.asyncClientStreamingCall(
            ((Channel) channel).newCall(COLLECT, CallOptions.DEFAULT),
            new StreamObserver<String>() {
              private String value;

              @Override
              public void onNext(String v) {
                value = v;
              }

              @Override
              public void onError(Throwable t) {
                result.set(failed(t));
                done.countDown();
              }

              @Override
              public void onCompleted() {
                result.set(new String[] {value, "OK", null});
                done.countDown();
              }
            });
    for (int i = 0; i < n; i++) {
      requests.onNext("item " + i);
    }
    requests.onCompleted();
    if (!done.await(10, TimeUnit.SECONDS)) {
      throw new IllegalStateException("client-streaming call did not complete");
    }
    return result.get();
  }
}
