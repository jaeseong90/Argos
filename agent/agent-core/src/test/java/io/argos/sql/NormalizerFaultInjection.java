/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sql;

/**
 * Test access to the work-budget constructor of {@link SqlNormalizer} for the agent's normalization
 * fixture ({@code io.argos.agent.core.sql.NormalizationCases}, failure injection {@code inject:
 * budget}): the constructor stays package-private in the shared module (C-297), so this test class
 * shares its package on the agent's test class path.
 */
public final class NormalizerFaultInjection {
  private NormalizerFaultInjection() {}

  /** A normalizer with {@code budgetPerChar} character reads per character (0 fails always). */
  public static SqlNormalizer withBudget(
      boolean backslashEscape, int maxLength, boolean keepHints, int budgetPerChar) {
    return new SqlNormalizer(backslashEscape, maxLength, keepHints, budgetPerChar);
  }
}
