/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.grpc;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The gRPC server of the app (port {@code sample.grpc.port}, 0 = a free port) and the client
 * channel to {@code sample.grpc.target} (empty = the app's own server), both built through the
 * public grpc-java builders, as applications do.
 */
@Component
public class GrpcEndpoints implements SmartLifecycle {
  private final int configuredPort;
  private final String configuredTarget;
  private volatile Server server;
  private volatile ManagedChannel channel;

  public GrpcEndpoints(
      @Value("${sample.grpc.port:0}") int configuredPort,
      @Value("${sample.grpc.target:}") String configuredTarget) {
    this.configuredPort = configuredPort;
    this.configuredTarget = configuredTarget == null ? "" : configuredTarget.strip();
  }

  @Override
  public void start() {
    try {
      server = ServerBuilder.forPort(configuredPort).addService(Greeter.service()).build().start();
    } catch (IOException e) {
      throw new IllegalStateException("gRPC server did not start on port " + configuredPort, e);
    }
    channel = ManagedChannelBuilder.forTarget(target()).usePlaintext().build();
  }

  @Override
  public void stop() {
    if (channel != null) {
      channel.shutdownNow();
    }
    if (server != null) {
      server.shutdownNow();
      try {
        server.awaitTermination(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @Override
  public boolean isRunning() {
    return server != null && !server.isShutdown();
  }

  /**
   * Starts before the embedded web server (and stops after it): a client that waits for the HTTP
   * port, as the agent harness does, must never reach an endpoint before the channel exists.
   */
  @Override
  public int getPhase() {
    return SmartLifecycle.DEFAULT_PHASE - 4096;
  }

  /** The port the server listens on. */
  public int port() {
    return server == null ? -1 : server.getPort();
  }

  /** The client target: the configured one, else the app's own server. */
  public String target() {
    return configuredTarget.isEmpty() ? "127.0.0.1:" + port() : configuredTarget;
  }

  /** "self" or the configured target. */
  public String targetDescription() {
    return configuredTarget.isEmpty() ? "self" : configuredTarget;
  }

  public ManagedChannel channel() {
    return channel;
  }
}
