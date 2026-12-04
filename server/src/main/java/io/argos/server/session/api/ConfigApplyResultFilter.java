/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session.api;

import io.argos.proto.v1.ConfigApplyResult;

/**
 * Takes the {@code ConfigApplyResult}s of pushes that are not configuration changes before the
 * {@link ConfigApplyResultSink} sees them (ADR-0010 C-279 (6): the start and the stop of a
 * profiling session carry their own change ids). Called on the stream's thread; returns quickly and
 * never throws.
 */
public interface ConfigApplyResultFilter {

  /**
   * Whether {@code result} answers a push of this filter (then it is handled here and not passed
   * on).
   *
   * @param instanceId the instance of the session the message arrived on
   * @param result the message as received
   */
  boolean claim(int instanceId, ConfigApplyResult result);
}
