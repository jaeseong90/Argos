/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ingest.api;

/**
 * Told about every {@code DB_TARGET} dictionary text an agent sends ({@code
 * vendor://host:port/name}, 10 §6.3): the entity catalog discovers the databases an application
 * uses from them (ADR-0011 C-295 (1)).
 *
 * <p>Called by {@code DictionaryResolver} on the session stream's thread, before the entry is
 * queued for PostgreSQL and whatever the dictionary caps decide later. Implementations return
 * quickly (memory only, no database round trip) and never throw; the resolver catches anything
 * thrown, so a failing listener never drops a dictionary entry.
 */
@FunctionalInterface
public interface DbTargetListener {

  /**
   * A {@code DB_TARGET} text of {@code instanceId}'s session in {@code appId}.
   *
   * @param appId the application
   * @param instanceId the sending instance (resolves a loopback database host to its machine)
   * @param text the dictionary text as sent (at most 8 KiB, 11 §4.4)
   */
  void onDbTarget(int appId, int instanceId, String text);
}
