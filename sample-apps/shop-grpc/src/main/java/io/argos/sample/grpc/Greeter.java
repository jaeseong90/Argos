/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.grpc;

import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Service {@code demo.Greeter} without code generation (a UTF-8 string marshaller):
 *
 * <ul>
 *   <li>{@code SayHello} (unary): {@code hello <name>};
 *   <li>{@code StreamHellos} (server streaming): as many responses as the request asks for (at most
 *       100);
 *   <li>{@code Slow} (unary): answers after the requested milliseconds (at most 10,000);
 *   <li>{@code Fail} (unary): closes with the status code the request names.
 * </ul>
 */
final class Greeter {
  static final String SERVICE = "demo.Greeter";

  static final MethodDescriptor.Marshaller<String> STRING =
      new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(String value) {
          return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String parse(InputStream stream) {
          try {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        }
      };

  static final MethodDescriptor<String, String> SAY_HELLO =
      method("SayHello", MethodDescriptor.MethodType.UNARY);
  static final MethodDescriptor<String, String> STREAM_HELLOS =
      method("StreamHellos", MethodDescriptor.MethodType.SERVER_STREAMING);
  static final MethodDescriptor<String, String> SLOW =
      method("Slow", MethodDescriptor.MethodType.UNARY);
  static final MethodDescriptor<String, String> FAIL =
      method("Fail", MethodDescriptor.MethodType.UNARY);

  private Greeter() {}

  private static MethodDescriptor<String, String> method(
      String name, MethodDescriptor.MethodType type) {
    return MethodDescriptor.<String, String>newBuilder()
        .setType(type)
        .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
        .setRequestMarshaller(STRING)
        .setResponseMarshaller(STRING)
        .build();
  }

  static ServerServiceDefinition service() {
    return ServerServiceDefinition.builder(SERVICE)
        .addMethod(
            SAY_HELLO,
            ServerCalls.asyncUnaryCall(
                (String name, StreamObserver<String> response) -> {
                  response.onNext("hello " + name);
                  response.onCompleted();
                }))
        .addMethod(
            STREAM_HELLOS,
            ServerCalls.asyncServerStreamingCall(
                (String count, StreamObserver<String> response) -> {
                  int n = Math.max(0, Math.min(100, Integer.parseInt(count)));
                  for (int i = 0; i < n; i++) {
                    response.onNext("hello " + i);
                  }
                  response.onCompleted();
                }))
        .addMethod(
            SLOW,
            ServerCalls.asyncUnaryCall(
                (String millis, StreamObserver<String> response) -> {
                  try {
                    Thread.sleep(Math.max(0, Math.min(10_000, Long.parseLong(millis))));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  response.onNext("slept " + millis);
                  response.onCompleted();
                }))
        .addMethod(
            FAIL,
            ServerCalls.asyncUnaryCall(
                (String code, StreamObserver<String> response) ->
                    response.onError(
                        Status.Code.valueOf(code)
                            .toStatus()
                            .withDescription("failed on purpose: " + code)
                            .asRuntimeException())))
        .build();
  }
}
