/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.entity.EntityAliasService;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The host entity of a host agent report (docs/27 sections 2.1 and 3.3.3, ADR-0011 C-336): one
 * entity per machine whichever producer saw it first.
 *
 * <ul>
 *   <li>Without an EC2 instance id the entity is the normalised {@code host.name} (the identity the
 *       Java agent's Hello uses), aliases followed.
 *   <li>On EC2 ({@code host.id} {@code i-...}) the alias {@code ec2:<instance id>} is resolved
 *       first: when an entity has it (AWS EC2 discovery, or this host agent earlier) the report
 *       goes to that entity and the host name becomes one of its aliases, so a Java agent on the
 *       same machine with a custom host name lands on it too. Otherwise the host name entity is
 *       created and gets the alias.
 * </ul>
 *
 * The producer source is {@code integration} (an alias may be added by it). An alias the catalog
 * refuses (an operator-registered entity of its own under the key, the alias limit) is not retried
 * for 10 minutes; the report still lands on the resolved entity.
 */
public class HostEntityResolver {

  private static final Logger LOG = LoggerFactory.getLogger(HostEntityResolver.class);

  /** The alias prefix of an EC2 instance (docs/27 section 2.1). */
  public static final String EC2_ALIAS_PREFIX = "ec2:";

  private static final Pattern EC2_ID = Pattern.compile("i-[0-9a-f]{8,32}");

  private final EntityCatalog catalog;
  private final @Nullable EntityAliasService aliases;
  private final Cache<String, Boolean> refused =
      Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(10)).build();

  public HostEntityResolver(EntityCatalog catalog, @Nullable EntityAliasService aliases) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.aliases = aliases;
  }

  /** Whether {@code hostId} is an EC2 instance id. */
  public static boolean isEc2InstanceId(@Nullable String hostId) {
    return hostId != null && EC2_ID.matcher(hostId).matches();
  }

  /**
   * The host entity of a report, created or refreshed (last seen, the host agent's tags).
   *
   * @param host the normalised host name
   * @param env the environment the agent was installed with, or null
   * @param tags the host agent's entity tags (os, cloud_region ...)
   * @param ec2InstanceId the EC2 instance id, or null
   * @param seen the report time
   */
  public long resolve(
      String host,
      @Nullable String env,
      Map<String, String> tags,
      @Nullable String ec2InstanceId,
      Instant seen) {
    String ec2Key = isEc2InstanceId(ec2InstanceId) ? EC2_ALIAS_PREFIX + ec2InstanceId : null;
    if (ec2Key != null) {
      Optional<Long> byInstance = catalog.existing(EntityKind.HOST, ec2Key);
      if (byInstance.isPresent()) {
        // The EC2 integration named the entity (its Name tag mapping); the report keeps that name.
        String name = catalog.find(byInstance.get()).map(EntityView::name).orElse(host);
        long id =
            catalog.upsertSeen(
                new EntityUpsert(
                    EntityKind.HOST, ec2Key, name, env, tags, EntitySources.INTEGRATION),
                seen);
        if (catalog.resolveId(EntityKind.HOST, host) != id) {
          alias(host, id);
        }
        return id;
      }
    }
    long id =
        catalog.upsertSeen(
            new EntityUpsert(EntityKind.HOST, host, host, env, tags, EntitySources.INTEGRATION),
            seen);
    if (ec2Key != null && catalog.resolveId(EntityKind.HOST, ec2Key) != id) {
      alias(ec2Key, id);
    }
    return id;
  }

  private void alias(String key, long entityId) {
    if (aliases == null) {
      return;
    }
    String cacheKey = key + "\u0000" + entityId;
    if (refused.getIfPresent(cacheKey) != null) {
      return;
    }
    try {
      aliases.add(EntityKind.HOST, key, entityId, EntitySources.INTEGRATION, null);
    } catch (EntityAliasService.AliasRefusedException e) {
      refused.put(cacheKey, Boolean.TRUE);
      LOG.info(
          "A host alias of the host agent was not added ({}); the reports stay on entity {}",
          e.refusal(),
          entityId);
    } catch (RuntimeException e) {
      refused.put(cacheKey, Boolean.TRUE);
      LOG.warn(
          "A host alias of the host agent could not be stored: {}", e.getClass().getSimpleName());
    }
  }
}
