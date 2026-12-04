/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.grpc;

import io.argos.sample.common.diag.JavaRuntime;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringBootVersion;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The endpoints of shop-grpc (README.md). Every gRPC endpoint answers 200 with the call's status
 * code ({@code code}) and result, so that the HTTP transaction itself does not fail.
 */
@RestController
public class GrpcController {
  private final GrpcEndpoints grpc;

  public GrpcController(GrpcEndpoints grpc) {
    this.grpc = grpc;
  }

  /** Readiness of the app (catalog "none": the smoke runner and the agent harness wait for it). */
  @GetMapping("/")
  public String index() {
    return ShopGrpcApplication.APP_NAME;
  }

  @GetMapping("/api/runtime")
  public Map<String, Object> runtime() {
    Map<String, Object> info = new LinkedHashMap<>(JavaRuntime.describe());
    info.put("app", ShopGrpcApplication.APP_NAME);
    info.put("framework", "Spring Boot " + SpringBootVersion.getVersion());
    info.put("grpcServer", grpc.isRunning() ? "on" : "off");
    info.put("grpcPort", grpc.port());
    info.put("grpcTarget", grpc.targetDescription());
    return info;
  }

  /** A blocking-stub unary call {@code SayHello}. */
  @GetMapping("/api/grpc/unary")
  public Map<String, Object> unary(@RequestParam(name = "name", defaultValue = "kim") String name) {
    return blocking(grpc.channel(), Greeter.SAY_HELLO, name, 10_000);
  }

  /** A future-stub unary call {@code SayHello}. */
  @GetMapping("/api/grpc/future")
  public Map<String, Object> future(@RequestParam(name = "name", defaultValue = "lee") String name)
      throws InterruptedException {
    try {
      String value =
          ClientCalls.futureUnaryCall(
                  grpc.channel().newCall(Greeter.SAY_HELLO, CallOptions.DEFAULT), name)
              .get(10, TimeUnit.SECONDS);
      return result("OK", value);
    } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
      return failure(e.getCause() != null ? e.getCause() : e);
    }
  }

  /** An async-stub unary call {@code SayHello}; the response completes on a gRPC thread. */
  @GetMapping("/api/grpc/async")
  public Map<String, Object> async(@RequestParam(name = "name", defaultValue = "park") String name)
      throws InterruptedException, ExecutionException, java.util.concurrent.TimeoutException {
    CompletableFuture<Map<String, Object>> done = new CompletableFuture<>();
    ClientCalls.asyncUnaryCall(
        grpc.channel().newCall(Greeter.SAY_HELLO, CallOptions.DEFAULT),
        name,
        new StreamObserver<String>() {
          private String value;

          @Override
          public void onNext(String v) {
            value = v;
          }

          @Override
          public void onError(Throwable t) {
            done.complete(failure(t));
          }

          @Override
          public void onCompleted() {
            Map<String, Object> out = result("OK", value);
            out.put("thread", Thread.currentThread().getName());
            done.complete(out);
          }
        });
    return done.get(10, TimeUnit.SECONDS);
  }

  /** A blocking server-streaming call {@code StreamHellos} of {@code count} responses. */
  @GetMapping("/api/grpc/stream")
  public Map<String, Object> stream(@RequestParam(name = "count", defaultValue = "5") int count) {
    int received = 0;
    try {
      Iterator<String> it =
          ClientCalls.blockingServerStreamingCall(
              grpc.channel(),
              Greeter.STREAM_HELLOS,
              CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
              String.valueOf(count));
      while (it.hasNext()) {
        it.next();
        received++;
      }
      Map<String, Object> out = result("OK", null);
      out.put("received", received);
      return out;
    } catch (StatusRuntimeException e) {
      return failure(e);
    }
  }

  /** {@code Slow} that sleeps {@code ms} under a deadline of {@code deadline} milliseconds. */
  @GetMapping("/api/grpc/deadline")
  public Map<String, Object> deadline(
      @RequestParam(name = "ms", defaultValue = "1000") long ms,
      @RequestParam(name = "deadline", defaultValue = "200") long deadline) {
    return blocking(grpc.channel(), Greeter.SLOW, String.valueOf(ms), deadline);
  }

  /** {@code Fail} with the status {@code code}. */
  @GetMapping("/api/grpc/fail")
  public Map<String, Object> fail(
      @RequestParam(name = "code", defaultValue = "NOT_FOUND") String code) {
    Status.Code known = Status.Code.valueOf(code);
    return blocking(grpc.channel(), Greeter.FAIL, known.name(), 10_000);
  }

  /** {@code SayHello} to a loopback port nobody listens on: UNAVAILABLE (connection refused). */
  @GetMapping("/api/grpc/unavailable")
  public Map<String, Object> unavailable() throws IOException {
    int port;
    try (ServerSocket free = new ServerSocket()) {
      free.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      port = free.getLocalPort();
    }
    ManagedChannel refused =
        ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
    try {
      Map<String, Object> out = blocking(refused, Greeter.SAY_HELLO, "nobody", 5_000);
      out.put("port", port);
      return out;
    } finally {
      refused.shutdownNow();
    }
  }

  private static Map<String, Object> blocking(
      io.grpc.Channel channel,
      io.grpc.MethodDescriptor<String, String> method,
      String request,
      long deadlineMs) {
    try {
      String value =
          ClientCalls.blockingUnaryCall(
              channel,
              method,
              CallOptions.DEFAULT.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS),
              request);
      return result("OK", value);
    } catch (StatusRuntimeException e) {
      return failure(e);
    }
  }

  private static Map<String, Object> result(String code, String value) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("code", code);
    if (value != null) {
      out.put("value", value);
    }
    return out;
  }

  private static Map<String, Object> failure(Throwable error) {
    Status status = Status.fromThrowable(error);
    Map<String, Object> out = result(status.getCode().name(), null);
    if (status.getCause() != null) {
      out.put("cause", status.getCause().getClass().getName());
    }
    return out;
  }
}
