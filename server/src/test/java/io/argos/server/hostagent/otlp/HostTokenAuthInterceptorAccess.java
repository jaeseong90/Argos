/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import org.jspecify.annotations.Nullable;

/** Test access to the package-private parts of {@link HostTokenAuthInterceptor}. */
public final class HostTokenAuthInterceptorAccess {

  private HostTokenAuthInterceptorAccess() {}

  /** {@link HostTokenAuthInterceptor#bearer}. */
  public static @Nullable String bearer(@Nullable String authorization) {
    return HostTokenAuthInterceptor.bearer(authorization);
  }
}
