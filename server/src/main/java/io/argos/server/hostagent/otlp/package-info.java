/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The OTLP metrics intake of the host agent on the collector port (docs/27 section 3.3.2, ADR-0011
 * C-336, SEC-142, SEC-143): the hand-bound {@code MetricsService/Export}, its host token
 * interceptor, the request limits and the conversion of hostmetrics and nginx receiver output into
 * the {@code host_*} and {@code nginx_*} series of docs/27 section 2.2.
 *
 * <p>Owner: INFRA-HOST lane.
 */
package io.argos.server.hostagent.otlp;
