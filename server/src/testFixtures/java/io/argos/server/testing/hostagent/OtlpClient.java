/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.hostagent;

import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.grpc.CallOptions;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * A minimal OTLP/gRPC metrics client, as an OpenTelemetry Collector's {@code otlp_grpc} exporter
 * calls the Argos collector port: {@code MetricsService/Export} over TLS, gzip, with {@code
 * authorization: Bearer <host token>} (ADR-0011 C-336 tests).
 */
public final class OtlpClient implements AutoCloseable {

  /** {@code opentelemetry.proto.collector.metrics.v1.MetricsService/Export}. */
  public static final MethodDescriptor<ExportMetricsServiceRequest, ExportMetricsServiceResponse>
      EXPORT =
          MethodDescriptor.<ExportMetricsServiceRequest, ExportMetricsServiceResponse>newBuilder()
              .setType(MethodDescriptor.MethodType.UNARY)
              .setFullMethodName("opentelemetry.proto.collector.metrics.v1.MetricsService/Export")
              .setRequestMarshaller(
                  ProtoUtils.marshaller(ExportMetricsServiceRequest.getDefaultInstance()))
              .setResponseMarshaller(
                  ProtoUtils.marshaller(ExportMetricsServiceResponse.getDefaultInstance()))
              .build();

  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private final ManagedChannel channel;

  private OtlpClient(ManagedChannel channel) {
    this.channel = channel;
  }

  /** A TLS client to {@code localhost:port} trusting {@code caCertificate}. */
  public static OtlpClient tls(int port, Path caCertificate) {
    return new OtlpClient(AgentChannels.tls("localhost", port, caCertificate));
  }

  /** The outcome of one export. */
  public record Result(
      Status.Code code,
      @Nullable String description,
      long rejectedDataPoints,
      @Nullable String errorMessage) {

    /** OK with no rejected data point. */
    public boolean accepted() {
      return code == Status.Code.OK && rejectedDataPoints == 0;
    }
  }

  /** Exports {@code request} with {@code token} (null: no authorization header), gzip. */
  public Result export(@Nullable String token, ExportMetricsServiceRequest request) {
    Metadata headers = new Metadata();
    if (token != null) {
      headers.put(AUTHORIZATION, "Bearer " + token);
    }
    try {
      ExportMetricsServiceResponse r =
          ClientCalls.blockingUnaryCall(
              ClientInterceptors.intercept(
                  channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
              EXPORT,
              CallOptions.DEFAULT.withCompression("gzip").withDeadlineAfter(30, TimeUnit.SECONDS),
              request);
      return new Result(
          Status.Code.OK,
          null,
          r.hasPartialSuccess() ? r.getPartialSuccess().getRejectedDataPoints() : 0,
          r.hasPartialSuccess() ? r.getPartialSuccess().getErrorMessage() : null);
    } catch (StatusRuntimeException e) {
      return new Result(e.getStatus().getCode(), e.getStatus().getDescription(), 0, null);
    }
  }

  @Override
  public void close() {
    channel.shutdownNow();
    try {
      channel.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
