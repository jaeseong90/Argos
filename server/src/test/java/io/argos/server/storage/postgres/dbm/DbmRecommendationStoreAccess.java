/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.dbm;

import java.util.Map;

/** Test access to the package-private parts of {@link DbmRecommendationStore}. */
public final class DbmRecommendationStoreAccess {

  private DbmRecommendationStoreAccess() {}

  /** {@link DbmRecommendationStore#detailJson(Map)}. */
  public static String detailJson(Map<String, Object> detail) {
    return DbmRecommendationStore.detailJson(detail);
  }
}
