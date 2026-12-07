/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.time.Instant;
import java.util.Map;

/**
 * An entity as the catalog holds it (ADR-0011 C-288).
 *
 * @param id the entity id ({@link EntityIds})
 * @param kind the kind
 * @param identityKey the identity
 * @param name the display name
 * @param env the environment, or null
 * @param tags the merged current tags of every source (admin tags win over collected ones),
 *     built-in keys included
 * @param appId the {@code app_id} of a service (or of an instance's service), else null
 * @param instanceId the {@code instance_id} of an instance, else null
 * @param firstSeen first registration
 * @param lastSeen last refresh by any producer
 */
public record EntityView(
    long id,
    EntityKind kind,
    String identityKey,
    String name,
    String env,
    Map<String, String> tags,
    Integer appId,
    Integer instanceId,
    Instant firstSeen,
    Instant lastSeen) {}
