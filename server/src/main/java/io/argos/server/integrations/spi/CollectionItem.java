/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import io.argos.server.entity.api.DatabaseIdentity;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One thing the runner collects from a target (ADR-0011 C-295 (4), docs/21 section 3): a Spring
 * bean in {@code io.argos.server.integrations..}; the runner finds every bean of this type.
 *
 * <p>Rules for implementations (docs/20 section 2 principle 5, docs/21 section 3.3):
 *
 * <ul>
 *   <li>Only {@link FixedSql} constants through {@link SqlSession}; no transaction is opened (the
 *       session is in autocommit, read-only); results are bounded by {@code maxRows}.
 *   <li>The run stays within {@link CollectionContext#remaining()}.
 *   <li>A missing privilege or feature is a {@link Capability}, not an exception: {@link #check}
 *       says it before {@link #collect} runs.
 *   <li>Nothing collected is logged; points go to {@link CollectionContext#metrics()}.
 * </ul>
 */
public interface CollectionItem {

  /** An item id: the label {@code item} of {@code argos_integration_status}. */
  Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,31}");

  /** The id ({@link #ID}). */
  String id();

  /** The vendors the item supports. */
  Set<DatabaseIdentity.Vendor> vendors();

  /** The interval when the target does not set one. */
  Duration defaultInterval();

  /** The shortest interval an operator may set (protects the target, docs/21 section 3.3). */
  Duration minimumInterval();

  /** Whether a new target collects it unless the operator turns it off. */
  boolean enabledByDefault();

  /**
   * Whether the operator may turn it off ({@code connection} may not: it is the target's health).
   */
  default boolean optional() {
    return true;
  }

  /**
   * The privilege and feature check (docs/21 section 5.2), run after each new connection and every
   * hour. The default: available.
   */
  default Capability check(SqlSession session, TargetInfo target) throws SQLException {
    return Capability.available();
  }

  /** One collection run. */
  ItemResult collect(CollectionContext context) throws SQLException;
}
