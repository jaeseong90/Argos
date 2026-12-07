/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

/**
 * A SQL text fixed in the code (SEC-100 (3), docs/20 section 8, docs/21 section 3.3): collectors
 * run only these on a monitored database, never a text built from user input or collected data. An
 * instance can only be made by {@link #of}, and an ArchUnit rule ({@code IntegrationRulesTest})
 * allows that call only in a static initializer, so every instance is a constant of the class that
 * declares it. The text carries no literals that come from outside: values are bound as parameters
 * of the statement.
 */
public final class FixedSql {

  /** Longest text (a statement of a collector is far shorter). */
  public static final int MAX_LENGTH = 16_384;

  private final String text;

  private FixedSql(String text) {
    this.text = text;
  }

  /**
   * A constant SQL text; call it only to initialise a {@code static final} field.
   *
   * @throws IllegalArgumentException for a blank or too long text, or one with a NUL character
   */
  public static FixedSql of(String text) {
    if (text == null || text.isBlank() || text.length() > MAX_LENGTH || text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("invalid fixed SQL text");
    }
    return new FixedSql(text);
  }

  /** The text. */
  public String text() {
    return text;
  }

  @Override
  public String toString() {
    return text;
  }
}
