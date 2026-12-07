/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import org.jspecify.annotations.Nullable;

/**
 * The operator's choice for one collection item of one target ({@code integration_targets.items}).
 *
 * @param enabled whether the item is collected
 * @param intervalSeconds the interval, or null for the item's default
 */
public record ItemSetting(boolean enabled, @Nullable Integer intervalSeconds) {}
