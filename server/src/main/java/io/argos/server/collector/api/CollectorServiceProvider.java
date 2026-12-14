/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.collector.api;

import io.grpc.ServerServiceDefinition;

/**
 * A gRPC service another component serves on the collector port (ADR-0011 C-336: the OTLP metrics
 * intake of the host agent). The listener adds it next to {@code argos.v1.AgentService}, under the
 * same TLS, message size, metadata and connection limits; the owner intercepts it with its own
 * authentication (the agent token interceptor chain does not apply to it).
 */
public interface CollectorServiceProvider {

  /** The intercepted service definition. */
  ServerServiceDefinition definition();
}
