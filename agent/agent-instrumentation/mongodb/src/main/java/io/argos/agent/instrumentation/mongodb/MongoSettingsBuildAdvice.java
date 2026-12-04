/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code MongoClientSettings.Builder.build()}: the agent's command listener
 * is added to the builder unless its listener list holds one already (a builder copied from
 * settings built before, or a second {@code build()} of the same builder), so that every client
 * reports each command once ({@link MongoCommandListenerHelper#install}). The builder's private
 * list is read, never written; the settings that {@code build()} returns are the application's plus
 * the listener. No MongoDB type appears here; the helper casts.
 */
public final class MongoSettingsBuildAdvice {
  private MongoSettingsBuildAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(
      @Advice.This Object builder, @Advice.FieldValue("commandListeners") Object listeners) {
    if (Argos.skip(MongoModule.MODULE_ID)) {
      return;
    }
    MongoCommandListenerHelper.install(builder, listeners);
  }
}
