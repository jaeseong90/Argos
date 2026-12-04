/* SPDX-License-Identifier: Apache-2.0 */

/**
 * The internal interface of the log component (ADR-0010 C-280 (10)): {@link
 * io.argos.server.logs.api.LogIntake} with the transport-free {@link
 * io.argos.server.logs.api.LogLine} and {@link io.argos.server.logs.api.LogOrigin}. The gRPC
 * collector is one intake; a later file shipper or HTTP intake uses the same types.
 *
 * <p>Owner: C-280.
 */
package io.argos.server.logs.api;
