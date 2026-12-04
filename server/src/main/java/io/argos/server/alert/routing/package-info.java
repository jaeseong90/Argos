/* SPDX-License-Identifier: Apache-2.0 */

/**
 * Alert label routing and inhibition (ADR-0010 C-274; 12 §5.4, §5.5): the labels of a notification
 * ({@link io.argos.server.alert.routing.AlertLabels}), label matchers with a linear-time glob
 * ({@link io.argos.server.alert.routing.LabelMatcher}, {@link
 * io.argos.server.alert.routing.GlobPattern}), the ordered notification policies and the inhibition
 * rules ({@link io.argos.server.alert.routing.RoutingConfig}), their JSON ({@link
 * io.argos.server.alert.routing.RoutingCodec}) and their management and preview ({@link
 * io.argos.server.alert.routing.RoutingService}).
 *
 * <p>Owner: C-274.
 */
package io.argos.server.alert.routing;
