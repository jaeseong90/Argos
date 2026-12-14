/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.collector.grpc.Inbound;
import io.argos.server.collector.grpc.InboundMarshaller;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;

/**
 * The OTLP metrics service on the collector port (opentelemetry-proto v1.9.0 {@code
 * opentelemetry.proto.collector.metrics.v1.MetricsService}, ADR-0011 C-336), bound by hand: the
 * method descriptor with the collector's bounded request marshaller ({@link InboundMarshaller}: the
 * decompressed size limit of {@code argos.collector.max-message-bytes}, a malformed message as a
 * violation instead of an exception) and {@link HostIntake#export} as the unary handler. The caller
 * intercepts it ({@link HostTokenAuthInterceptor}).
 */
public final class OtlpMetricsServiceDefinition {

  /** The gRPC service name of OTLP metrics. */
  public static final String SERVICE = "opentelemetry.proto.collector.metrics.v1.MetricsService";

  /** The full name of the Export method. */
  public static final String EXPORT = SERVICE + "/Export";

  private OtlpMetricsServiceDefinition() {}

  /** The Export method with requests bounded to {@code maxMessageBytes} decompressed bytes. */
  public static MethodDescriptor<Inbound<ExportMetricsServiceRequest>, ExportMetricsServiceResponse>
      exportMethod(long maxMessageBytes) {
    return MethodDescriptor
        .<Inbound<ExportMetricsServiceRequest>, ExportMetricsServiceResponse>newBuilder()
        .setType(MethodDescriptor.MethodType.UNARY)
        .setFullMethodName(EXPORT)
        .setRequestMarshaller(
            new InboundMarshaller<>(ExportMetricsServiceRequest.parser(), maxMessageBytes))
        .setResponseMarshaller(
            ProtoUtils.marshaller(ExportMetricsServiceResponse.getDefaultInstance()))
        .build();
  }

  /** The service (not yet intercepted). */
  public static ServerServiceDefinition of(HostIntake intake, long maxMessageBytes) {
    return ServerServiceDefinition.builder(SERVICE)
        .addMethod(exportMethod(maxMessageBytes), ServerCalls.asyncUnaryCall(intake::export))
        .build();
  }
}
