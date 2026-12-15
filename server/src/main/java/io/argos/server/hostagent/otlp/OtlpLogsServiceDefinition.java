/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.collector.grpc.Inbound;
import io.argos.server.collector.grpc.InboundMarshaller;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;

/**
 * The OTLP logs service on the collector port (opentelemetry-proto v1.9.0 {@code
 * opentelemetry.proto.collector.logs.v1.LogsService}, ADR-0011 C-340), bound by hand like {@link
 * OtlpMetricsServiceDefinition}: the collector's bounded request marshaller and {@link
 * HostLogIntake#export} as the unary handler. The caller intercepts it with the same address
 * failure limiter and host token check as the metrics service.
 */
public final class OtlpLogsServiceDefinition {

  /** The gRPC service name of OTLP logs. */
  public static final String SERVICE = "opentelemetry.proto.collector.logs.v1.LogsService";

  /** The full name of the Export method. */
  public static final String EXPORT = SERVICE + "/Export";

  private OtlpLogsServiceDefinition() {}

  /** The Export method with requests bounded to {@code maxMessageBytes} decompressed bytes. */
  public static MethodDescriptor<Inbound<ExportLogsServiceRequest>, ExportLogsServiceResponse>
      exportMethod(long maxMessageBytes) {
    return MethodDescriptor
        .<Inbound<ExportLogsServiceRequest>, ExportLogsServiceResponse>newBuilder()
        .setType(MethodDescriptor.MethodType.UNARY)
        .setFullMethodName(EXPORT)
        .setRequestMarshaller(
            new InboundMarshaller<>(ExportLogsServiceRequest.parser(), maxMessageBytes))
        .setResponseMarshaller(
            ProtoUtils.marshaller(ExportLogsServiceResponse.getDefaultInstance()))
        .build();
  }

  /** The service (not yet intercepted). */
  public static ServerServiceDefinition of(HostLogIntake intake, long maxMessageBytes) {
    return ServerServiceDefinition.builder(SERVICE)
        .addMethod(exportMethod(maxMessageBytes), ServerCalls.asyncUnaryCall(intake::export))
        .build();
  }
}
