/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session.api;

import org.jspecify.annotations.Nullable;

/**
 * Told when an agent Hello was accepted and its session registered (ADR-0011 C-295 (1): the entity
 * catalog registers the service, the instance and the host of every session). Never told about a
 * check-only Hello or a refused one.
 *
 * <p>Called on the gRPC thread of the Hello after the instance row is written and the session is
 * registered, outside the per-application lock. Implementations return quickly (no database round
 * trip on this thread) and never throw; {@code HelloService} catches and logs anything thrown, so a
 * failing listener never refuses a session.
 */
@FunctionalInterface
public interface SessionStartListener {

  /** A session started. */
  void onSessionStart(Started started);

  /**
   * What the accepted Hello registered.
   *
   * @param appId {@code apps.id}
   * @param appName {@code apps.name}
   * @param env {@code apps.env}
   * @param instanceId {@code instances.id}
   * @param instanceName the stored instance name
   * @param host {@code AgentHello.host} as sent (null when blank)
   * @param appVersion {@code AgentHello.app_version} (null when blank)
   */
  record Started(
      int appId,
      String appName,
      String env,
      int instanceId,
      String instanceName,
      @Nullable String host,
      @Nullable String appVersion) {}
}
