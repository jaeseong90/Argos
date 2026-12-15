/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.hostagent;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.RetryInfo;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceResponse;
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
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * A minimal OTLP/gRPC metrics and logs client, as an OpenTelemetry Collector's {@code otlp_grpc}
 * exporter calls the Argos collector port: {@code MetricsService/Export} and {@code
 * LogsService/Export} over TLS, gzip, with {@code authorization: Bearer <host token>} (ADR-0011
 * C-336, C-340 tests).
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

  /** {@code opentelemetry.proto.collector.logs.v1.LogsService/Export}. */
  public static final MethodDescriptor<ExportLogsServiceRequest, ExportLogsServiceResponse>
      EXPORT_LOGS =
          MethodDescriptor.<ExportLogsServiceRequest, ExportLogsServiceResponse>newBuilder()
              .setType(MethodDescriptor.MethodType.UNARY)
              .setFullMethodName("opentelemetry.proto.collector.logs.v1.LogsService/Export")
              .setRequestMarshaller(
                  ProtoUtils.marshaller(ExportLogsServiceRequest.getDefaultInstance()))
              .setResponseMarshaller(
                  ProtoUtils.marshaller(ExportLogsServiceResponse.getDefaultInstance()))
              .build();

  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private final ManagedChannel channel;
  private final boolean owned;

  private OtlpClient(ManagedChannel channel, boolean owned) {
    this.channel = channel;
    this.owned = owned;
  }

  /** A TLS client to {@code localhost:port} trusting {@code caCertificate}. */
  public static OtlpClient tls(int port, Path caCertificate) {
    return new OtlpClient(AgentChannels.tls("localhost", port, caCertificate), true);
  }

  /**
   * A client on an existing channel to the collector port, for example the channel of a {@code
   * FakeAgent} (the same connection, so the same client address); {@link #close} leaves the channel
   * open.
   */
  public static OtlpClient on(ManagedChannel channel) {
    return new OtlpClient(channel, false);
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

  /**
   * The outcome of one logs export.
   *
   * @param code the status
   * @param description the status description
   * @param rejectedLogRecords the partial success's rejected records
   * @param errorMessage the partial success's message
   * @param retryDelaySeconds the RetryInfo delay of a refusal, -1 without one (not retried)
   */
  public record LogResult(
      Status.Code code,
      @Nullable String description,
      long rejectedLogRecords,
      @Nullable String errorMessage,
      long retryDelaySeconds) {

    /** OK with no rejected record. */
    public boolean accepted() {
      return code == Status.Code.OK && rejectedLogRecords == 0;
    }
  }

  /** Exports log records with {@code token} (null: no authorization header), gzip. */
  public LogResult exportLogs(@Nullable String token, ExportLogsServiceRequest request) {
    Metadata headers = new Metadata();
    if (token != null) {
      headers.put(AUTHORIZATION, "Bearer " + token);
    }
    try {
      ExportLogsServiceResponse r =
          ClientCalls.blockingUnaryCall(
              ClientInterceptors.intercept(
                  channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
              EXPORT_LOGS,
              CallOptions.DEFAULT.withCompression("gzip").withDeadlineAfter(30, TimeUnit.SECONDS),
              request);
      return new LogResult(
          Status.Code.OK,
          null,
          r.hasPartialSuccess() ? r.getPartialSuccess().getRejectedLogRecords() : 0,
          r.hasPartialSuccess() ? r.getPartialSuccess().getErrorMessage() : null,
          -1);
    } catch (StatusRuntimeException e) {
      long delay = -1;
      com.google.rpc.Status status = StatusProto.fromThrowable(e);
      if (status != null) {
        for (Any detail : status.getDetailsList()) {
          if (detail.is(RetryInfo.class)) {
            try {
              delay = detail.unpack(RetryInfo.class).getRetryDelay().getSeconds();
            } catch (InvalidProtocolBufferException ignored) {
              delay = 0;
            }
          }
        }
      }
      return new LogResult(e.getStatus().getCode(), e.getStatus().getDescription(), 0, null, delay);
    }
  }

  @Override
  public void close() {
    if (!owned) {
      return;
    }
    channel.shutdownNow();
    try {
      channel.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
